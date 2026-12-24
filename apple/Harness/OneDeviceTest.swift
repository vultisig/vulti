// One-device vaults (docs/SPEC.md 6.27, docs/APP-PROTOCOL.md "Setup on one
// device"), with the real engines: setup on one device with no network,
// nothing saved until the code and key are checked, the QR code (4) and the picture
// key (5) each opening the vault on that device, another vault's key
// refused, the decoy, and Add device with the picture key, which makes it
// a two-device vault with a new key, shown on both, and revokes both old keys. Its own devices and vaults.
import Foundation

enum OneDeviceTest {
    static let vault = "solo vault"
    static let pass = "copper lantern 42"

    static func run() async throws {
        print("-- one-device vaults: setup alone, the QR code and the picture key, Add device")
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
              "the QR code's share (4) and the picture key's (5), with the same vault key")

        // The keys as the screens make them: a QR under a passphrase, a picture.
        var qrKey = try EmergencyKeys.sealCode(r.emergency!, spare: r.sealedSpare, decoyEpoch: 0, passphrase: pass, name: vault)
        var png = try pictureKey(r.picture!)
        let check0 = EmergencyCheck(share: r.stored.share, decoyEpoch: 0)
        let fromQR = try EmergencyKeys.open(qrKey, passphrase: pass), fromPic = try EmergencyKeys.open(picture: png)
        check(try await thrown { try check0.verify(fromQR) } == nil && (fromQR.shareFor(own: r.stored.share).deviceId()) == emergencyDeviceId(),
              "the QR code passes its check, as key 4")
        check(try await thrown { try check0.verify(fromPic) } == nil && (fromPic.shareFor(own: r.stored.share).deviceId()) == spareKeyId(),
              "the picture key passes its check, as key 5")

        // Saved once both are checked; it opens with no flags.
        try SetupHost.commit(alone, store: m.store)
        let saved = try m.load(vault)!
        check(saved.isOneDevice && !saved.keyNotChecked && !saved.spareNotChecked, "saved, with no key flagged")
        try m.store.setVault(saved)
        check(m.store.vaultIsOneDevice, "the locked home knows its main vault is on one device")
        let d = try await UnlockedDevice.start(stored: saved, unlocked: r.unlocked, store: m.store, outcome: nil,
                                               quick: nil, grant: nil, onState: { _ in })
        try await d.save(EntryList.new(site: "solo.example", username: "ann", password: "pw-solo", notes: ""))
        d.lock()

        // The backup reminder (SPEC.md 6.27 "Reminders"): kept in the slot.
        let one = try m.load(vault)!
        let (ul, _) = try EmergencyKeys.unlock(one, with: fromQR)
        let es = try ul.reconcile(vault: one.vault, log: one.log, now: VaultOps.now()).entries
        let now = VaultOps.now(), day: UInt64 = 24 * 3600
        check(one.backup.mark == nil && one.backup.due(es, now: now) && !one.backup.due([], now: now),
              "no backup yet: due once the vault holds something")
        try m.store.setBackedUp(one, entries: es, at: now)
        let marked = try m.load(vault)!
        check(marked.backup.mark?.at == now && !marked.backup.due(es, now: now + 30 * day),
              "after a backup, kept in the slot: not due while nothing changed, even a month on")
        let more = es + es
        check(!marked.backup.due(more, now: now + 6 * day) && marked.backup.due(more, now: now + 8 * day),
              "changed since: due only once the backup is more than 7 days old")

        // Automatic backup (SPEC.md 6.17): the folder and file name, kept with the mark.
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent("vulti-auto-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let name = VaultBackup.autoFileName()
        check(name.hasPrefix("Vulti backup ") && name.hasSuffix(".vultibackup") && name.count == "Vulti backup 000000.vultibackup".count
              && name != VaultBackup.autoFileName(), "automatic backup: a random file name, not the vault's")
        let auto = BackupMark.Auto(folder: try VaultBackup.bookmark(of: folder), file: name)
        try m.store.setAutoBackup(marked, auto)
        try m.store.setBackedUp(marked, entries: more, at: now + 1)
        let kept = try m.load(vault)!
        check(kept.backup.auto == auto && kept.backup.mark?.at == now + 1, "automatic backup: kept in the slot, and a saved backup leaves it")
        try VaultBackup.writeAuto(Data("first backup".utf8), to: auto)
        try VaultBackup.writeAuto(Data("second".utf8), to: auto)
        let written = try FileManager.default.contentsOfDirectory(atPath: folder.path)
        let last = try Data(contentsOf: folder.appendingPathComponent(name))
        check(written == [name] && last == Data("second".utf8),
              "automatic backup: one file, the new backup in place of the last")
        try FileManager.default.removeItem(at: folder)
        check((try? VaultBackup.writeAuto(Data("x".utf8), to: auto)) == nil, "automatic backup: a folder that is gone is a failure, not a new folder")
        try m.store.setAutoBackup(kept, nil)
        let off = try m.load(vault)!
        check(off.backup.auto == nil && off.backup.mark?.at == now + 1, "automatic backup: off, the folder is forgotten and the mark stays")

        let q = try EmergencyTest.recover(m, qrKey, typed: vault, passphrase: pass)
        check(!q.stored.isDecoy && q.hosts == ["solo.example"] && q.key.deviceId() == emergencyDeviceId(), "the QR code opens the vault")
        check(try EmergencyTest.recover(m, picture: png, typed: vault) == ["solo.example"], "so does the picture key")
        let wrong = await thrown { _ = try EmergencyKeys.open(qrKey, passphrase: "not the passphrase") }
        check(wrong.map(FailureText.describe) == "Wrong passphrase", "a wrong passphrase: \"Wrong passphrase\"")

        // Another one-device vault's key opens nothing here.
        let o = Device("Solo Other")
        let of = try o.find("other solo")
        let other = try SetupHost.prepareAlone(identity: o.identity, name: "other solo", slot: of.slot, decoySlot: of.decoySlot)
        let otherKey = try EmergencyKeys.sealCode(other.result.emergency!, spare: other.result.sealedSpare, decoyEpoch: 0,
                                                  passphrase: pass, name: "other solo")
        check(EmergencyTest.replaced { try EmergencyTest.recover(m, otherKey, typed: vault, passphrase: pass) },
              "another vault's key: \"This key no longer opens the vault\"")
        let otherCheck = await thrown { try check0.verify(try EmergencyKeys.open(otherKey, passphrase: pass)) }
        check(otherCheck.map(FailureText.describe) == "That isn't this vault's key", "and fails the check")

        // Any other name opens the decoy, with the code or the key, as anywhere.
        let decoy = try EmergencyTest.recover(m, qrKey, typed: "not the name", passphrase: pass)
        check(decoy.stored.isDecoy && decoy.hosts.isEmpty, "a wrong name and a key open the empty decoy vault")

        // Make a new code and key (the code or key was lost): this device and the QR code make a
        // new share and a new code and key. Nothing is saved until both are checked.
        let made = try OneDeviceKeys.reshare(q.stored, key: q.key)
        check([UInt8](made.share.members()) == [1, emergencyDeviceId(), spareKeyId()]
              && made.key.deviceId() == emergencyDeviceId() && made.spare.deviceId() == spareKeyId()
              && made.share.epoch() > q.stored.share.epoch(),
              "Make a new code and key: a new share and new keys 4 and 5, at a later epoch, with the same vault key")
        let newQR = try EmergencyKeys.sealCode(made.key, spare: made.sealedSpare, decoyEpoch: 0, passphrase: pass, name: vault)
        let newPng = try pictureKey(made.picture)
        check(try EmergencyTest.recover(m, qrKey, typed: vault, passphrase: pass).hosts == ["solo.example"],
              "before the check, nothing is saved: the old keys still open the vault")
        let newCheck = EmergencyCheck(share: made.share, decoyEpoch: 0)
        let pass4 = await thrown { try newCheck.verify(try EmergencyKeys.open(newQR, passphrase: pass)) }
        let pass5 = await thrown { try newCheck.verify(try EmergencyKeys.open(picture: newPng)) }
        let oldFails = await thrown { try newCheck.verify(try EmergencyKeys.open(qrKey, passphrase: pass)) }
        check(pass4 == nil && pass5 == nil && oldFails != nil, "the new keys pass their checks; an old key fails them")
        try OneDeviceKeys.commit(q.stored, share: made.share, store: m.store)
        check(try EmergencyTest.recover(m, newQR, typed: vault, passphrase: pass).hosts == ["solo.example"]
              && EmergencyTest.recover(m, picture: newPng, typed: vault) == ["solo.example"],
              "saved: the new QR code and the new picture key open the vault")
        check(EmergencyTest.replaced { try EmergencyTest.recover(m, qrKey, typed: vault, passphrase: pass) }
              && EmergencyTest.replaced { try EmergencyTest.recover(m, picture: png, typed: vault) },
              "the old keys: \"This key no longer opens the vault\"")
        check(try m.load(vault)!.isOneDevice, "still a one-device vault")
        let oldQR = qrKey
        qrKey = newQR
        png = newPng

        // Restore on a new device: a backup (version 2, with the vault's
        // public part) and the code and the key; this device is lost.
        let open = try EmergencyTest.recover(m, qrKey, typed: vault, passphrase: pass)
        let file = try open.unlocked.backupHeader(vault: open.stored.vault, share: open.stored.share, log: open.stored.log,
                                                  blobs: [], withFiles: true, now: VaultOps.now())
        let head = try restoreHead(file)
        let fresh = Device("Solo Replacement")
        let ff = try fresh.find(vault)
        check(ff.vault == nil, "the new device has no vault of that name: No vault here")
        let kQR = try EmergencyKeys.open(qrKey, passphrase: pass), kPic = try EmergencyKeys.open(picture: png)
        let prepared = try RestoreOnNewDevice.prepare(head: head, kPic, kQR, identity: fresh.identity, name: vault,
                                                      slot: ff.slot, decoySlot: ff.decoySlot)
        let restoredHosts = try prepared.unlocked.reconcile(vault: prepared.stored.vault, log: prepared.stored.log,
                                                            now: VaultOps.now()).entries.map(\.host)
        check(restoredHosts == ["solo.example"] && prepared.stored.isOneDevice && prepared.stored.deviceId == 1
              && [UInt8](prepared.made.share.members()) == [1, emergencyDeviceId(), spareKeyId()]
              && prepared.stored.vaultPublicKey == open.stored.vaultPublicKey,
              "restore: the backup and the code and the key (picture first) open the vault: its login, as id 1 with a new code and key")
        check(try fresh.find(vault).vault == nil, "restore: nothing saved before the new keys are checked")
        let restoredQR = try EmergencyKeys.sealCode(prepared.made.key, spare: prepared.made.sealedSpare, decoyEpoch: 0,
                                                    passphrase: pass, name: vault)
        let restoredPng = try pictureKey(prepared.made.picture)
        let rCheck = EmergencyCheck(share: prepared.made.share, decoyEpoch: 0)
        let r4 = await thrown { try rCheck.verify(try EmergencyKeys.open(restoredQR, passphrase: pass)) }
        let r5 = await thrown { try rCheck.verify(try EmergencyKeys.open(picture: restoredPng)) }
        check(r4 == nil && r5 == nil, "restore: the new keys pass their checks")
        try RestoreOnNewDevice.commit(prepared, store: fresh.store)
        check(try EmergencyTest.recover(fresh, restoredQR, typed: vault, passphrase: pass).hosts == ["solo.example"]
              && EmergencyTest.recover(fresh, picture: restoredPng, typed: vault) == ["solo.example"],
              "restore: saved; the new keys open it on the new device")
        check(EmergencyTest.replaced { try EmergencyTest.recover(fresh, qrKey, typed: vault, passphrase: pass) },
              "restore: the old keys no longer open it there")
        let either = try RestoreOnNewDevice.prepare(head: head, kQR, kPic, identity: fresh.identity, name: vault,
                                                    slot: ff.slot, decoySlot: ff.decoySlot)
        check(either.stored.vaultPublicKey == open.stored.vaultPublicKey, "restore: the keys in either order")
        func refused(_ head: Data, _ a: EmergencyKey, _ b: EmergencyKey) -> String? {
            do {
                _ = try RestoreOnNewDevice.prepare(head: head, a, b, identity: fresh.identity, name: vault,
                                                   slot: ff.slot, decoySlot: ff.decoySlot)
                return nil
            } catch { return RestoreOnNewDevice.describe(error) }
        }
        let oldK = try EmergencyKeys.open(oldQR, passphrase: pass)
        check(refused(head, oldK, kPic) == "These keys weren't made together",
              "restore: an old key with a new one: \"These keys weren't made together\"")
        let o4 = try EmergencyKeys.open(otherKey, passphrase: pass)
        let o5 = try EmergencyKeys.open(picture: try pictureKey(other.result.picture!))
        check(refused(head, o4, o5) == "This backup isn't from this vault",
              "restore: another vault's keys: \"This backup isn't from this vault\"")
        check(refused(Data("Title,URL,Username,Password\r\n\(String(repeating: "x", count: 80))".utf8), kQR, kPic)
              == "This file is not a Vulti backup", "restore: a CSV: \"This file is not a Vulti backup\"")

        // Rename (SPEC.md 6.27): here alone, with no QR. In the decoy vault
        // nothing is written; then back to the old name for what follows.
        let renamed = "solo renamed"
        let slotsBefore = m.slotFiles.count
        let decoyHere = try m.find("not the name").vault!
        try RenameHost.alone(stored: decoyHere, store: m.store, newSlot: try m.find(renamed).slot)
        check(try m.find(renamed).vault?.isDecoy == true && m.slotFiles.count == slotsBefore,
              "rename in the decoy vault writes nothing")
        try RenameHost.alone(stored: try m.find(vault).vault!, store: m.store, newSlot: try m.find(renamed).slot)
        check(try m.find(renamed).vault.map { !$0.isDecoy && $0.isOneDevice } == true
              && m.find(vault).vault?.isDecoy == true && m.slotFiles.count == slotsBefore,
              "rename on one device: the new name opens the vault, the old one only the decoy; the same number of slots")
        check(try EmergencyTest.recover(m, qrKey, typed: renamed, passphrase: pass).hosts == ["solo.example"],
              "and the key opens it under the new name")
        try RenameHost.alone(stored: try m.find(renamed).vault!, store: m.store, newSlot: try m.find(vault).slot)
        // Onto another vault's name here: refused, nothing written.
        let mf = try m.find("other here")
        let o2 = try SetupHost.prepareAlone(identity: m.identity, name: "other here", slot: mf.slot, decoySlot: mf.decoySlot)
        try SetupHost.commit(o2, store: m.store)
        let taken = await thrown { try RenameHost.alone(stored: try m.find(vault).vault!, store: m.store,
                                                         newSlot: try m.find("other here").slot) }
        check(taken as? RenameError == .nameInUse && (try? m.find("other here").vault?.vaultPublicKey) == o2.result.stored.vaultPublicKey
              && (try? m.find(vault).vault?.isDecoy) == false,
              "rename onto another vault's name here is refused, and both vaults stay")

        // Add device with the picture key (5), one step (SPEC.md 6.27 "Add
        // device"): the new device takes 2, the vault is on two devices with
        // a new emergency key (4), shown on both, and both old keys stop working.
        let picOpen = try EmergencyKeys.open(picture: png)
        let stored = try m.find(vault).vault!
        let (unlocked, share5) = try EmergencyKeys.unlock(stored, with: picOpen)
        let hosts = try unlocked.reconcile(vault: stored.vault, log: stored.log, now: VaultOps.now()).entries.map(\.host)
        let n = Device("Solo Mac")
        let added = try await EmergencyTest.addWithKeyShown(m, (stored, unlocked, share5, hosts), n)
        let after = try m.load(vault)!, onNew = try n.load(vault)!
        check(added.id == 2 && Set(after.roster.keys) == [1, 2] && onNew.roster == after.roster && onNew.deviceId == 2,
              "Add device with the picture key: the new device took id 2")
        check(after.isTwoDevice && !after.isOneDevice && [UInt8](after.share.members()) == [1, 2, emergencyDeviceId()]
              && [UInt8](onNew.share.members()) == [1, 2, emergencyDeviceId()],
              "the vault is on two devices and a new emergency key: members 1, 2 and 4")
        let newKey = added.hostKey
        check(newKey?.deviceId() == emergencyDeviceId() && newKey?.epoch() == after.share.epoch()
              && newKey?.vaultPublicKey() == after.vaultPublicKey
              && (try? added.guestKey?.toBytes()) == (try? newKey?.toBytes()) && added.guestKey != nil,
              "the new key reaches both devices, the same key on each")
        check(after.keyNotChecked && onNew.keyNotChecked, "both devices say the new key is not checked yet")
        check(EmergencyTest.replaced { try EmergencyTest.recover(m, qrKey, typed: vault, passphrase: pass) }
              && EmergencyTest.replaced { try EmergencyTest.recover(m, picture: png, typed: vault) },
              "both old keys stopped working")
        // The new key, made as the key screens make it, passes its check on
        // either device and opens the vault with either device's share.
        let addedQR = try EmergencyKeys.seal(newKey!, decoyEpoch: 0, passphrase: pass, name: vault)
        let newOpen = try EmergencyKeys.open(addedQR, passphrase: pass)
        let checkHost = await thrown { try EmergencyCheck(share: after.share, decoyEpoch: 0).verify(newOpen) }
        let checkNew = await thrown { try EmergencyCheck(share: onNew.share, decoyEpoch: 0).verify(newOpen) }
        check(checkHost == nil && checkNew == nil, "the new key passes its check on both devices")
        check((try? EmergencyKeys.unlock(after, with: newOpen)) != nil && (try? EmergencyKeys.unlock(onNew, with: newOpen)) != nil,
              "and opens the vault with either device")
        try m.store.setKeyUnchecked(after, false, reload: true)
        check(try m.load(vault)!.keyNotChecked == false, "a passed check clears the flag")
        let pair = try await unlock(host: n, guest: m, vault: vault)
        let synced = await settled(pair)
        let count = await pair.host.session.contents.entries.count
        check(synced && count == 1, "the two devices unlock together, and the new one gets the login")
        pair.lock()
    }

    /// The preamble and head of a backup held in memory (`VaultBackup.head`).
    static func restoreHead(_ file: Data) throws -> Data {
        let pre = Int(backupPreambleLength())
        return file.prefix(pre + Int(try backupHeaderLength(preamble: file.prefix(pre))))
    }

    static func pictureKey(_ picture: HiddenPicture) throws -> Data {
        try EmergencyTest.hiddenPNG(picture)
    }
}
