// One-device vaults (docs/SPEC.md 6.27, docs/APP-PROTOCOL.md "Setup on one
// device"), with the real engines: setup on one device with no network,
// nothing saved until the keys are checked, the QR key (4) and the picture
// key (5) each opening the vault on that device, another vault's key
// refused, the decoy, and Add device with the picture key, which makes it
// a two-device vault and revokes both keys. Its own devices and vaults.
import Foundation

enum OneDeviceTest {
    static let vault = "solo vault"
    static let pass = "copper lantern 42"

    static func run() async throws {
        print("-- one-device vaults: setup alone, the QR key and the picture key, Add device")
        let m = Device("Solo Phone")
        let found = try m.find(vault)
        check(found.vault == nil, "no vault of that name yet")
        let alone = try SetupHost.prepareAlone(identity: m.identity, name: vault, slot: found.slot, decoySlot: found.decoySlot)
        let r = alone.result
        check(try m.find(vault).vault == nil, "prepared but not saved: leaving now leaves nothing behind")
        check([UInt8](r.stored.share.members()) == [1, emergencyDeviceId(), spareKeyId()] && r.stored.isOneDevice
              && r.stored.deviceIds == [1] && Set(r.stored.roster.keys) == [1],
              "members 1, 4 and 5; the roster is this device alone")
        check(r.emergency?.deviceId() == emergencyDeviceId() && r.spare?.deviceId() == spareKeyId()
              && r.emergency?.vaultPublicKey() == r.stored.vaultPublicKey && r.spare?.vaultPublicKey() == r.stored.vaultPublicKey,
              "the QR key's share (4) and the picture key's (5), with the same vault key")

        // The keys as the screens make them: a QR under a passphrase, a picture.
        let qrKey = try EmergencyKeys.seal(r.emergency!, decoyEpoch: 0, passphrase: pass, name: vault)
        let pic = try EmergencyKeys.picture(r.spare!, decoyEpoch: 0)
        let png = PictureCodec.png(rgba: pic.render(size: emergencyPictureSize()), size: Int(emergencyPictureSize()))!
        let check0 = EmergencyCheck(share: r.stored.share, decoyEpoch: 0)
        let fromQR = try EmergencyKeys.open(qrKey, passphrase: pass), fromPic = try EmergencyKeys.open(picture: png)
        check(try await thrown { try check0.verify(fromQR) } == nil && (fromQR.shareFor(own: r.stored.share).deviceId()) == emergencyDeviceId(),
              "the QR key passes its check, as key 4")
        check(try await thrown { try check0.verify(fromPic) } == nil && (fromPic.shareFor(own: r.stored.share).deviceId()) == spareKeyId(),
              "the picture key passes its check, as key 5")

        // Saved once both are checked; it opens with no flags.
        try SetupHost.commit(alone, store: m.store)
        let saved = try m.load(vault)!
        check(saved.isOneDevice && !saved.keyNotChecked && !saved.spareNotChecked, "saved, with no key flagged")
        try m.store.setMain(saved)
        check(m.store.mainIsOneDevice, "the locked home knows its main vault is on one device")
        let d = try await UnlockedDevice.start(stored: saved, unlocked: r.unlocked, store: m.store, outcome: nil,
                                               quick: nil, grant: nil, onState: { _ in })
        try await d.save(EntryList.new(site: "solo.example", username: "ann", password: "pw-solo", notes: ""))
        d.lock()

        // Each key opens it on this device.
        let q = try EmergencyTest.recover(m, qrKey, typed: vault, passphrase: pass)
        check(!q.stored.isDecoy && q.hosts == ["solo.example"] && q.key.deviceId() == emergencyDeviceId(), "the QR key opens the vault")
        check(try EmergencyTest.recover(m, picture: png, typed: vault) == ["solo.example"], "so does the picture key")
        let wrong = await thrown { _ = try EmergencyKeys.open(qrKey, passphrase: "not the passphrase") }
        check(wrong.map(FailureText.describe) == "Wrong passphrase", "a wrong passphrase: \"Wrong passphrase\"")

        // Another one-device vault's key opens nothing here.
        let o = Device("Solo Other")
        let of = try o.find("other solo")
        let other = try SetupHost.prepareAlone(identity: o.identity, name: "other solo", slot: of.slot, decoySlot: of.decoySlot)
        let otherKey = try EmergencyKeys.seal(other.result.emergency!, decoyEpoch: 0, passphrase: pass, name: "other solo")
        check(EmergencyTest.replaced { try EmergencyTest.recover(m, otherKey, typed: vault, passphrase: pass) },
              "another vault's key: \"This key no longer opens the vault\"")
        let otherCheck = await thrown { try check0.verify(try EmergencyKeys.open(otherKey, passphrase: pass)) }
        check(otherCheck.map(FailureText.describe) == "That isn't this vault's key", "and fails the check")

        // Any other name opens the decoy, with either key, as anywhere.
        let decoy = try EmergencyTest.recover(m, qrKey, typed: "not the name", passphrase: pass)
        check(decoy.stored.isDecoy && decoy.hosts.isEmpty, "a wrong name and a key open the empty decoy vault")

        // Add device with the picture key (5): the new device takes 2; the
        // vault has two devices and no key, and both keys stop working.
        let picOpen = try EmergencyKeys.open(picture: png)
        let stored = try m.find(vault).vault!
        let (unlocked, share5) = try EmergencyKeys.unlock(stored, with: picOpen)
        let hosts = try unlocked.reconcile(vault: stored.vault, log: stored.log, now: VaultOps.now()).entries.map(\.host)
        let n = Device("Solo Mac")
        let id = try await EmergencyTest.addWithKey(m, (stored, unlocked, share5, hosts), n)
        let after = try m.load(vault)!
        check(try id == 2 && Set(after.roster.keys) == [1, 2] && (n.load(vault)!.roster) == after.roster,
              "Add device with the picture key: the new device took id 2")
        check(after.isTwoDevice && !after.isOneDevice && [UInt8](after.share.members()) == [1, 2, 3],
              "the vault is on two devices, with no key")
        check(EmergencyTest.replaced { try EmergencyTest.recover(m, qrKey, typed: vault, passphrase: pass) }
              && EmergencyTest.replaced { try EmergencyTest.recover(m, picture: png, typed: vault) },
              "both keys stopped working")
        let pair = try await unlock(host: n, guest: m, vault: vault)
        let synced = await settled(pair)
        let count = await pair.host.session.contents.entries.count
        check(synced && count == 1, "the two devices unlock together, and the new one gets the login")
        pair.lock()
    }
}
