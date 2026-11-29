// Two-device vaults (docs/SPEC.md 6.21, docs/APP-PROTOCOL.md "Setup with two
// devices"), with the real engines over the loopback: setup with one guest
// and the emergency key run by the host, both devices unlocking, either
// device and the setup's key, the check and its flag, an export with one
// guest, the decoy export, recovery with the key and a new device, and Add
// device to three devices. Then setups hosted by a phone (any device hosts),
// with two and with three devices. Its own devices and vaults.
import Foundation

/// What each guest was told (`devices` in `assigned`).
final class Told: @unchecked Sendable {
    private let lock = NSLock()
    private var all: [String: Int] = [:]
    func set(_ k: String, _ v: Int) { lock.withLock { all[k] = v } }
    func get(_ k: String) -> Int? { lock.withLock { all[k] } }
}

enum TwoDeviceTest {
    static let vault = "two vault"
    static let pass = "lantern harbour 77"

    /// Setup of `typed` hosted by `host` (device 1) with `devices` devices;
    /// the guests scan in order and save, as the apps do.
    static func setUp(host: Device, guests: [Device], typed: String, devices: Int) async throws
        -> (host: SetupHost.Result, guests: [SetupGuest.Result]) {
        let qrs = [UInt8(2): OneShot<String>(), 3: OneShot<String>()]
        var hooks = SetupHostHooks()
        hooks.showQR = { slot, q in qrs[slot]!.resolve(q) }
        let hf = try host.find(typed)
        let h = Task { try await SetupHost.run(server: loop, identity: host.identity, store: host.store, name: typed,
                                               slot: hf.slot, decoySlot: hf.decoySlot, deviceName: host.name,
                                               devices: devices, hooks: hooks) }
        let assigned = Told()
        let gs = guests.enumerated().map { i, d in
            Task {
                let s = try splitQr(text: try await qrs[UInt8(i + 2)]!.wait())
                let f = try d.find(s.vaultName)
                var gh = SetupGuestHooks()
                gh.assigned = { _, n in assigned.set(d.name, n) }
                let r = try await SetupGuest.run(qr: s.qr, name: s.vaultName, slot: f.slot, decoySlot: f.decoySlot,
                                                 deviceName: d.name, identity: d.identity, locator: locator, hooks: gh)
                try d.store.saveSetup(r.stored, decoy: r.decoy)
                if !d.store.hasMain { try d.store.setMain(r.stored.vault) }
                return r
            }
        }
        let r = try await withTimeout(60) { try await h.value }
        var out: [SetupGuest.Result] = []
        for g in gs { out.append(try await withTimeout(10) { try await g.value }) }
        if !host.store.hasMain { try host.store.setMain(r.stored.vault) }
        check(guests.allSatisfy { assigned.get($0.name) == devices }, "each guest was told \(devices) devices")
        return (r, out)
    }

    /// Export from `host` (the vault as `typed`), the guests scanning in
    /// turn. The key, and its check for a two-device vault.
    static func export(host: Device, typed: String, guests: [Device], form: EmergencyForm) async throws -> EmergencyMade {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let port = try await server.start()
        defer { server.stop() }
        let loc = FixedHosts(hosts: [("decoy", ep(decoyPort)), (host.name, ep(port))])
        let stored = try host.find(typed).vault!
        let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
        let shown = Box<[UInt8]>()
        shown.value = []
        let h = Task {
            try await EmergencyHost.export(server: server, identity: host.identity, stored: stored, store: host.store,
                                           form: form, name: host.name,
                                           showQR: { n, q in shown.value?.append(n); qrs[n]!.resolve(q) })
        }
        let scans = guests.enumerated().map { i, g in
            Task {
                let s = try splitQr(text: try await qrs[UInt8(i + 1)]!.wait())
                guard let st = try g.find(s.vaultName).vault else { throw VaultNameError.missing }
                let answer = try await UnlockGuest.answer(
                    qr: s.qr, identity: g.identity, stored: st, name: g.name, locator: loc, approve: { _ in true },
                    rename: nil, add: nil, emergency: EmergencyGuest.Hooks(store: g.store, making: { _ in }))
                guard case .emergencyMade = answer else { throw ProtocolError.unexpected("not an export") }
            }
        }
        do {
            let made = try await withTimeout(60) { try await h.value }
            for s in scans { try await withTimeout(10) { try await s.value } }
            check(shown.value == Array(1 ... UInt8(guests.count)), "the export showed \(guests.count) QR(s), one per other device")
            return made
        } catch {
            qrs.values.forEach { $0.fail(error) }
            for s in scans { _ = try? await withTimeout(10) { try await s.value } }
            throw error
        }
    }

    static func qr(_ made: EmergencyMade) throws -> String {
        guard case .qr(let text) = made.key else { throw ProtocolError.unexpected("not a QR") }
        return text
    }

    static func members(_ d: Device) throws -> [UInt8] { [UInt8](try d.load(vault)!.share.members()) }
    static func flagged(_ d: Device) throws -> Bool { try d.load(vault)!.keyNotChecked }

    static func run() async throws {
        print("-- two-device vaults: setup, the key and its check, export, recovery, a third device")
        let m = Device("Two Mac"), p = Device("Two Phone")
        let (r, gs) = try await setUp(host: m, guests: [p], typed: vault, devices: 2)
        let ps = gs[0].stored
        check(r.emergency?.deviceId() == emergencyDeviceId() && r.emergency?.vaultPublicKey() == r.stored.vaultPublicKey,
              "the host ran the emergency key's session too, with the same vault key")
        check(r.stored.deviceId == 1 && ps.deviceId == 2 && Set(r.stored.roster.keys) == [1, 2] && r.stored.roster == ps.roster,
              "the roster has the two devices, ids 1 and 2")
        check(try members(m) == [1, 2, 4] && members(p) == [1, 2, 4] && r.stored.share.hasEmergencyKey(),
              "the shares are for 1, 2 and the key (4)")
        check(try m.load(vault)!.isTwoDevice && p.load(vault)!.isTwoDevice, "both see a two-device vault")
        check(try flagged(m) && !flagged(p), "the host saved \"key not checked\"; the guest keeps no flag")
        check(try m.find("not the name").vault?.keyNotChecked == false, "and the decoy vault keeps no flag")

        // A login from the host straight after setup; the flag survives the vault's own saves.
        let d = try await UnlockedDevice.start(stored: r.stored, unlocked: r.unlocked, store: m.store, outcome: nil,
                                               quick: nil, grant: nil, onState: { _ in })
        try await d.save(EntryList.new(site: "two.example", username: "ann", password: "pw-two", notes: ""))
        check(try flagged(m), "saving in the open vault keeps the flag")

        // The setup's key: either device and the key open the vault.
        let setupKey = try EmergencyKeys.seal(r.emergency!, decoyEpoch: 0, passphrase: pass, name: vault)
        for dev in [m, p] {
            let rec = try EmergencyTest.recover(dev, setupKey, typed: vault, passphrase: pass)
            // The phone has not had the login yet: it opens its own (empty) copy.
            check(!rec.stored.isDecoy && rec.hosts == (dev === m ? ["two.example"] : []), "\(dev.name) and the setup's key open the vault")
        }
        let pic = try EmergencyKeys.picture(r.emergency!, decoyEpoch: 0)
        let png = PictureCodec.png(rgba: pic.render(size: emergencyPictureSize()), size: Int(emergencyPictureSize()))!
        check(try EmergencyTest.recover(m, picture: png, typed: vault) == ["two.example"], "so does its picture")

        // The check: the key read back against the host's share.
        let check0 = EmergencyCheck(share: r.stored.share, decoyEpoch: 0)
        do { try check0.verify(try EmergencyKeys.open(picture: png)); check(true, "the saved picture passes the check") }
        catch { check(false, "the saved picture must pass the check: \(error)") }
        let other = try await setUp(host: Device("Two Other Mac"), guests: [Device("Two Other Phone")], typed: "other", devices: 2)
        let otherKey = try EmergencyKeys.seal(other.host.emergency!, decoyEpoch: 0, passphrase: pass, name: "other")
        do { try check0.verify(try EmergencyKeys.open(otherKey, passphrase: pass)); check(false, "another vault's key must fail") }
        catch { check(FailureText.describe(error) == "That isn't this vault's key", "another vault's key: \"That isn't this vault's key\"") }
        do { _ = try EmergencyKeys.open(setupKey, passphrase: "wrong passphrase"); check(false, "wrong passphrase") }
        catch { check(FailureText.describe(error) == "Wrong passphrase", "a wrong passphrase on the check: \"Wrong passphrase\"") }
        try m.store.setKeyUnchecked(r.stored, false, reload: false)
        try await d.save(EntryList.new(site: "two-b.example", username: "ann", password: "pw-two-b", notes: ""))
        check(try !flagged(m), "a passing check clears the flag, and the open vault's saves keep it cleared")
        d.lock()

        // Both devices unlock, as any vault.
        let pair = try await unlock(host: p, guest: m, vault: vault)
        check(await settled(pair), "the two devices unlock together")
        pair.lock()

        // Export with one guest: both deal, to 1, 2 and 4.
        let made = try await export(host: m, typed: vault, guests: [p], form: .qr(passphrase: pass))
        let key1 = try qr(made)
        check(try m.load(vault)!.share.epoch() == 1 && p.load(vault)!.share.epoch() == 1 && members(m) == [1, 2, 4],
              "the export moved both to epoch 1, members 1, 2 and 4")
        check(try made.check != nil && (flagged(m)) && !(flagged(p)), "a two-device export ends with the check, and the host flags the key")
        check([m, p].allSatisfy { dev in EmergencyTest.replaced { try EmergencyTest.recover(dev, setupKey, typed: vault, passphrase: pass) } },
              "the setup's key no longer opens the vault")
        check(try EmergencyTest.recover(p, key1, typed: vault, passphrase: pass).hosts.count == 2, "the new key does")
        do { try made.check!.verify(try EmergencyKeys.open(key1, passphrase: pass)); check(true, "the new key passes its check") }
        catch { check(false, "the new key must pass its check: \(error)") }
        try m.store.setKeyUnchecked(try m.load(vault)!, false, reload: true)
        check(try !flagged(m) && m.load(vault)!.share.epoch() == 1, "the check after the export clears the flag (the host is locked)")

        // The decoy vault: the same screens and one scan, nothing saved, a check that passes the same way.
        let fake = try await export(host: p, typed: "not the name", guests: [m], form: .qr(passphrase: pass))
        let fakeKey = try qr(fake)
        check(fakeKey.count == key1.count && fake.check != nil, "a decoy export looks the same, and ends with the check")
        do { try fake.check!.verify(try EmergencyKeys.open(fakeKey, passphrase: pass)); check(true, "its key passes its check") }
        catch { check(false, "the decoy key must pass its own check: \(error)") }
        check(try m.load(vault)!.share.epoch() == 1 && p.load(vault)!.share.epoch() == 1 && !flagged(m) && !flagged(p),
              "and nothing is saved or flagged anywhere")
        check(try EmergencyTest.recover(m, key1, typed: vault, passphrase: pass).hosts.count == 2, "the real key still works")
        let fakePic = try await export(host: m, typed: "not the name", guests: [p], form: .picture)
        check(try fakePic.check != nil && (m.load(vault)!.share.epoch()) == 1, "a decoy picture export too, saving nothing")

        // One device lost: the phone and the key bring in a new device, which takes id 1.
        let lostMac = try m.load(vault)!
        let survivor = try EmergencyTest.recover(p, key1, typed: vault, passphrase: pass)
        let n1 = Device("Two New Mac")
        let id1 = try await EmergencyTest.addWithKey(p, survivor, n1)
        let after = try p.load(vault)!
        check(try id1 == 1 && after.roster[1] == n1.identity.publicKey() && Set(after.roster.keys) == [1, 2]
              && n1.load(vault)!.roster == after.roster, "recovery: the new device took id 1; the roster still has two")
        check(after.isTwoDevice && [UInt8](after.share.members()) == [1, 2, 3], "the vault has two devices and no key")
        check(EmergencyTest.replaced { try EmergencyTest.recover(p, key1, typed: vault, passphrase: pass) }, "the key is used up")
        try m.store.save(lostMac)
        do { _ = try await unlock(host: p, guest: m, vault: vault); check(false, "the lost device must not unlock") }
        catch { check(true, "the lost device can no longer unlock") }
        let back = try await unlock(host: n1, guest: p, vault: vault)
        check(await settled(back), "the phone and the new device unlock together")
        back.lock()

        // The next export (both devices) makes it a two-device vault with a key.
        let made2 = try await export(host: p, typed: vault, guests: [n1], form: .picture)
        check(try members(p) == [1, 2, 4] && members(n1) == [1, 2, 4] && made2.check != nil && flagged(p),
              "the export after a recovery: members 1, 2 and 4 again, with the check and the flag")
        guard case .picture(let k2) = made2.key else { throw ProtocolError.unexpected("not a picture") }
        let png2 = PictureCodec.png(rgba: k2.render(size: emergencyPictureSize()), size: Int(emergencyPictureSize()))!
        check(try EmergencyTest.recover(n1, picture: png2, typed: vault).count == 2, "and its key opens the vault")

        // A third device: Add device with both; it takes id 3 and revokes the key.
        let n3 = Device("Two Third")
        let id3 = try await addDevice(host: p, typed: vault, survivor: n1, newPhone: n3)
        let three = try p.load(vault)!
        check(try id3 == 3 && Set(three.roster.keys) == [1, 2, 3] && (n1.load(vault)!.roster) == three.roster
              && (n3.load(vault)!.roster) == three.roster, "Add device: the new device took id 3, added to the roster on all three")
        check(!three.isTwoDevice && [UInt8](three.share.members()) == [1, 2, 3] && !three.keyNotChecked,
              "the vault has three devices, no key, no flag")
        check(EmergencyTest.replaced { try EmergencyTest.recover(p, picture: png2, typed: vault) }, "Add device revoked the key")
        let t = try await unlock(host: n3, guest: n1, vault: vault)
        let tSettled = await settled(t)
        let tCount = await t.host.session.contents.entries.count
        check(tSettled && tCount == 2, "the third device unlocks and gets the logins")
        t.lock()
        // With three devices an export needs both others again.
        let made3 = try await export(host: n1, typed: vault, guests: [p, n3], form: .qr(passphrase: pass))
        check(try made3.check == nil && (members(n1)) == [1, 2, 3, 4], "a three-device export: two scans, no check")

        // Any device hosts: a phone hosts a two-device setup with a Mac as guest...
        print("-- setup hosted by a phone")
        let hp = Device("Host Phone"), gm = Device("Guest Mac")
        let s2 = try await setUp(host: hp, guests: [gm], typed: "phone first", devices: 2)
        check(s2.host.stored.deviceId == 1 && s2.guests[0].stored.deviceId == 2 && s2.host.emergency != nil
              && s2.guests[0].stored.names[1] == hp.name, "a phone hosts as device 1; the guest has its name")
        let u2 = try await unlock(host: gm, guest: hp, vault: "phone first")
        check(await settled(u2), "and the two unlock together")
        u2.lock()
        // ...and a three-device setup.
        let h3 = Device("Host Android"), g1 = Device("Guest Phone"), g2 = Device("Guest Mac 2")
        let s3 = try await setUp(host: h3, guests: [g1, g2], typed: "phones three", devices: 3)
        check(try s3.host.emergency == nil && Set(s3.host.stored.roster.keys) == [1, 2, 3] && (members(h3, "phones three")) == [1, 2, 3],
              "a phone hosts a three-device setup, no key")
        let u3 = try await unlock(host: g1, guest: g2, vault: "phones three")
        check(await settled(u3), "its two guests unlock together")
        u3.lock()
    }

    static func members(_ d: Device, _ typed: String) throws -> [UInt8] { [UInt8](try d.load(typed)!.share.members()) }
}
