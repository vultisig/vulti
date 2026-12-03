// Two-device vaults (docs/SPEC.md 6.21, docs/APP-PROTOCOL.md "Setup with two
// devices"), with the real engines over the loopback: setup with one guest
// and the emergency key run by the host, both devices unlocking, either
// device and the setup's key, the check and its flag, an export with one
// guest, the decoy export, recovery with the key and a new device, and Add
// device to three devices. Then setups hosted by a phone (any device hosts),
// with two and with three devices. Its own devices and vaults.
import Foundation

enum TwoDeviceTest {
    static let vault = "two vault"
    static let pass = "lantern harbour 77"

    static func qr(_ made: EmergencyMade) throws -> String {
        guard case .qr(let text) = made.key else { throw ProtocolError.unexpected("not a QR") }
        return text
    }

    static func members(_ d: Device, _ typed: String = vault) throws -> [UInt8] { [UInt8](try d.load(typed)!.share.members()) }
    static func flagged(_ d: Device) throws -> Bool { try d.load(vault)!.keyNotChecked }

    static func run() async throws {
        print("-- two-device vaults: setup, the key and its check, export, recovery, a third device")
        let m = Device("Two Mac"), p = Device("Two Phone")
        let (r, gs) = try await setUp(vault, host: m, guests: [p], devices: 2)
        let ps = gs[0].stored
        check(r.emergency?.deviceId() == emergencyDeviceId() && r.emergency?.vaultPublicKey() == r.stored.vaultPublicKey,
              "the host ran the emergency key's session too, with the same vault key")
        check(r.stored.deviceId == 1 && ps.deviceId == 2 && Set(r.stored.roster.keys) == [1, 2] && r.stored.roster == ps.roster,
              "the roster has the two devices, ids 1 and 2")
        check(try members(m) == [1, 2, 4] && members(p) == [1, 2, 4] && r.stored.share.hasEmergencyKey(),
              "the shares are for 1, 2 and the key (4)")
        check(try m.load(vault)!.isTwoDevice && p.load(vault)!.isTwoDevice, "both see a two-device vault")
        check(gs[0].emergency?.deviceId() == emergencyDeviceId() && gs[0].emergency?.vaultPublicKey() == r.stored.vaultPublicKey,
              "the guest got the same emergency key from the host, to show it too")
        let gk = gs[0].emergency!, challenge = try ps.vault.unlockChallenge()
        let opened = try ps.vault.unlock(publicShares: try ps.share.publicShares(),
                                         partials: [try ps.share.partialUnlock(challenge: challenge), try gk.partialUnlock(challenge: challenge)])
        check(try opened.reconcile(vault: ps.vault, log: ps.log, now: VaultOps.now()).entries.isEmpty,
              "the guest opens the new vault itself, with its share and the key's")
        check(try flagged(m) && flagged(p), "both saved \"key not checked\"")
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
        let png = try EmergencyTest.hiddenPNG(r.picture!)
        check(try EmergencyTest.recover(m, picture: png, typed: vault) == ["two.example"]
              && EmergencyTest.recover(p, picture: png, typed: vault) == [],
              "so does a picture with the setup's picture key hidden in it, with either device")

        // The check: the key read back against the host's share.
        let check0 = EmergencyCheck(share: r.stored.share, decoyEpoch: 0)
        check(await thrown { try check0.verify(try EmergencyKeys.open(picture: png)) } == nil, "the saved picture passes the check")
        let other = try await setUp("other", host: Device("Two Other Mac"), guests: [Device("Two Other Phone")], devices: 2)
        let otherKey = try EmergencyKeys.seal(other.host.emergency!, decoyEpoch: 0, passphrase: pass, name: "other")
        let otherError = await thrown { try check0.verify(try EmergencyKeys.open(otherKey, passphrase: pass)) }
        check(otherError.map(FailureText.describe) == "That isn't this vault's key", "another vault's key: \"That isn't this vault's key\"")
        let wrongError = await thrown { _ = try EmergencyKeys.open(setupKey, passphrase: "wrong passphrase") }
        check(wrongError.map(FailureText.describe) == "Wrong passphrase", "a wrong passphrase on the check: \"Wrong passphrase\"")
        try m.store.setKeyUnchecked(r.stored, false, reload: false)
        try await d.save(EntryList.new(site: "two-b.example", username: "ann", password: "pw-two-b", notes: ""))
        check(try !flagged(m), "a passing check clears the flag, and the open vault's saves keep it cleared")
        d.lock()

        // Both devices unlock, as any vault.
        let pair = try await unlock(host: p, guest: m, vault: vault)
        check(await settled(pair), "the two devices unlock together")
        pair.lock()

        // Export with one guest: both deal, to 1, 2 and 4.
        let made = try await exportKey(host: m, typed: vault, guests: [p], form: .qr(passphrase: pass))
        let key1 = try qr(made)
        check(try m.load(vault)!.share.epoch() == 1 && p.load(vault)!.share.epoch() == 1 && members(m) == [1, 2, 4],
              "the export moved both to epoch 1, members 1, 2 and 4")
        check(try made.check != nil && (flagged(m)) && !(flagged(p)), "a two-device export ends with the check, and the host flags the key")
        check([m, p].allSatisfy { dev in EmergencyTest.replaced { try EmergencyTest.recover(dev, setupKey, typed: vault, passphrase: pass) } },
              "the setup's key no longer opens the vault")
        check(try EmergencyTest.recover(p, key1, typed: vault, passphrase: pass).hosts.count == 2, "the new key does")
        check(await thrown { try made.check!.verify(try EmergencyKeys.open(key1, passphrase: pass)) } == nil,
              "the new key passes its check")
        try m.store.setKeyUnchecked(try m.load(vault)!, false, reload: true)
        check(try !flagged(m) && m.load(vault)!.share.epoch() == 1, "the check after the export clears the flag (the host is locked)")

        // The decoy vault: the same screens and one scan, nothing saved, a check that passes the same way.
        let fake = try await exportKey(host: p, typed: "not the name", guests: [m], form: .qr(passphrase: pass))
        let fakeKey = try qr(fake)
        check(fakeKey.count == key1.count && fake.check != nil, "a decoy export looks the same, and ends with the check")
        check(await thrown { try fake.check!.verify(try EmergencyKeys.open(fakeKey, passphrase: pass)) } == nil,
              "its key passes its check")
        check(try m.load(vault)!.share.epoch() == 1 && p.load(vault)!.share.epoch() == 1 && !flagged(m) && !flagged(p),
              "and nothing is saved or flagged anywhere")
        check(try EmergencyTest.recover(m, key1, typed: vault, passphrase: pass).hosts.count == 2, "the real key still works")
        let fakePic = try await exportKey(host: m, typed: "not the name", guests: [p], form: .picture)
        check(try fakePic.check != nil && (m.load(vault)!.share.epoch()) == 1, "a decoy picture export too, saving nothing")
        guard case .picture(let fk) = fakePic.key else { throw ProtocolError.unexpected("not a picture") }
        let fakePng = try EmergencyTest.hiddenPNG(fk)
        check(await thrown { try fakePic.check!.verify(try EmergencyKeys.open(picture: fakePng)) } == nil
              && EmergencyTest.replaced { _ = try EmergencyTest.recover(m, picture: fakePng, typed: vault) },
              "its picture passes its check and opens nothing")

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
        check(await thrown { _ = try await unlock(host: p, guest: m, vault: vault) } != nil, "the lost device can no longer unlock")
        let back = try await unlock(host: n1, guest: p, vault: vault)
        check(await settled(back), "the phone and the new device unlock together")
        back.lock()

        // The next export (both devices) makes it a two-device vault with a key.
        let made2 = try await exportKey(host: p, typed: vault, guests: [n1], form: .picture)
        check(try members(p) == [1, 2, 4] && members(n1) == [1, 2, 4] && made2.check != nil && flagged(p),
              "the export after a recovery: members 1, 2 and 4 again, with the check and the flag")
        guard case .picture(let k2) = made2.key else { throw ProtocolError.unexpected("not a picture") }
        let png2 = try EmergencyTest.hiddenPNG(k2)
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
        let made3 = try await exportKey(host: n1, typed: vault, guests: [p, n3], form: .qr(passphrase: pass))
        check(try made3.check == nil && (members(n1)) == [1, 2, 3, 4], "a three-device export: two scans, no check")

        // Any device hosts: a phone hosts a two-device setup with a Mac as guest...
        print("-- setup hosted by a phone")
        let hp = Device("Host Phone"), gm = Device("Guest Mac")
        let s2 = try await setUp("phone first", host: hp, guests: [gm], devices: 2)
        check(s2.host.stored.deviceId == 1 && s2.guests[0].stored.deviceId == 2 && s2.host.emergency != nil
              && s2.guests[0].stored.names[1] == hp.name, "a phone hosts as device 1; the guest has its name")
        let u2 = try await unlock(host: gm, guest: hp, vault: "phone first")
        check(await settled(u2), "and the two unlock together")
        // The phone locks; the Mac, still open, shows its unlock code again
        // (a tap on its link status) and the phone scans it to open too.
        u2.guest.lock()
        check(await eventually { u2.host.state.linkedTo == nil }, "the phone locked: the open Mac is not linked")
        let again = try HostServer(bonjourName: nil, loopbackOnly: true)
        let againPort = try await again.start()
        let shown = OneShot<String>()
        let macStored = try gm.find("phone first").vault!
        let h = Task {
            try await UnlockHost.run(server: again, identity: gm.identity, stored: macStored, name: gm.name,
                                     showQR: { shown.resolve($0) })
        }
        let scanned = try splitQr(text: try await shown.wait())
        let phoneStored = try hp.find(scanned.vaultName).vault!
        let go = try await UnlockGuest.run(qr: scanned.qr, identity: hp.identity, stored: phoneStored, name: hp.name,
                                           locator: FixedHosts(hosts: [(gm.name, ep(againPort))]), approve: { _ in true })
        let ho = try await h.value
        u2.host.attachLink(channel: ho.channel, peerId: ho.peerId, peerName: ho.peerName)
        let reopened = try await UnlockedDevice.start(stored: phoneStored, unlocked: go.unlocked, store: hp.store, outcome: go,
                                                      quick: nil, grant: AuthGrant(context: nil), onState: { _ in })
        let linkedBoth = await eventually { u2.host.state.linkedTo == hp.name && reopened.state.linkedTo == gm.name }
        check(linkedBoth && u2.host.isLinked(to: ho.peerId),
              "the open Mac shows its code again; the phone scans it, opens, and the two are linked")
        let rp = Pair(host: u2.host, guest: reopened, hostState: Box(), guestState: Box(), askedName: "", server: again, port: againPort)
        check(await settled(rp), "and in sync")
        reopened.lock(); again.stop()
        u2.lock()
        // ...and a three-device setup.
        let h3 = Device("Host Android"), g1 = Device("Guest Phone"), g2 = Device("Guest Mac 2")
        let s3 = try await setUp("phones three", host: h3, guests: [g1, g2], devices: 3)
        check(try s3.host.emergency == nil && Set(s3.host.stored.roster.keys) == [1, 2, 3] && (members(h3, "phones three")) == [1, 2, 3],
              "a phone hosts a three-device setup, no key")
        let u3 = try await unlock(host: g1, guest: g2, vault: "phones three")
        check(await settled(u3), "its two guests unlock together")
        u3.lock()
    }
}
