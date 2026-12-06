// Add device (docs/APP-PROTOCOL.md "Add device"), from any device: a new
// phone replaces the lost one, a phone hosts while the Mac scans, and two
// phones replace a lost Mac. Last of the main run: it loses devices.
import Foundation

enum AddDeviceTest {
    /// From a bare three-device vault with a login: the Mac adds a new
    /// phone in the Android device's place, and every device ends with the
    /// vault open, the new one with the same records (docs/APP-PROTOCOL.md
    /// "Ending unlocked").
    static func endsUnlocked() async throws {
        print("-- add device: every device ends unlocked")
        let newPhone = Device("Test Unlocked Phone")
        let id = try await addDevice(typed: "main", survivor: phone, newPhone: newPhone)
        let o = lastOpened.value ?? []
        check(id == 3 && o.count == 3 && o.allSatisfy { $0?.name == "main" && $0?.isDecoy == false }
              && o[2]?.entries.isEmpty == false && Set(o.map { $0?.entries }).count == 1,
              "Add device: the Mac, the phone and the new phone end with the vault open, the new one with its records (\(o))")
        check(try newPhone.load("main")!.log.toBytes() != VaultLog().toBytes(), "the new phone saved the vault's records")
    }

    static func run() async throws {
        print("-- add device: a new phone takes the lost phone's place")
        try mac.reload(); try phone.reload()
        // An earlier section deleted the vault on the Android device; it comes
        // back as the lost phone, holding what it had.
        let lostCopy = android.stored!
        // Deleting the second vault above took the Mac's decoy slot with it; a
        // real unlock makes it again.
        let warm = try await unlock(host: mac, guest: phone)
        let warmed = await settled(warm)
        let decoyBack = await eventually { (try? mac.find("not the name").vault?.isDecoy) == true }
        check(warmed && decoyBack,
              "a real unlock gives the Mac its decoy vault back")
        warm.lock()
        try mac.reload(); try phone.reload()
        let epoch = mac.stored.share.epoch()
        let key = mac.stored.vaultPublicKey
        let spare = Device("Test Spare Phone")
        // From the decoy vault: the same steps, then a failure, and nothing changes.
        let fromDecoy = await thrown { _ = try await addDevice(typed: "not the name", survivor: phone, newPhone: spare) }
        check(fromDecoy as? AddDeviceError == .failed && fromDecoy.map(FailureText.describe) == "Could not add the device",
              "Add device from the decoy vault ends with \"Could not add the device\"")
        check(try spare.find("main").vault == nil && spare.slotFiles.isEmpty && mac.load("main")!.share.epoch() == epoch
              && phone.load("main")!.share.epoch() == epoch, "and nothing was saved on any device")
        let newPhone = Device("Test New Phone")
        let id = try await addDevice(typed: "main", survivor: phone, newPhone: newPhone)
        try mac.reload(); try phone.reload()
        let added = try newPhone.load("main")!
        check(id == 3 && added.deviceId == 3, "the new phone took the lost phone's id")
        do {
            let j = joins.value!
            let all: [UInt8: String] = [1: mac.name, 2: phone.name, 3: newPhone.name]
            check([mac.name, phone.name, newPhone.name].allSatisfy { j[$0]!.last == JoinProgress(joined: all, newcomer: 3, complete: true) },
                  "Add device: the picture ends complete with the new phone's name on all three")
            check(j.values.allSatisfy { js in js.seen.dropLast().allSatisfy { !$0.complete && !$0.edge(1, 3) && !$0.edge(2, 3) } }
                  && j[newPhone.name]!.seen.first?.joined == [3: newPhone.name],
                  "the new phone's lines stay empty until the key pieces are handed out")
            check(!(j[mac.name]!.seen.contains { $0.joined[3] != nil && $0.joined[3] != newPhone.name }),
                  "the lost phone's name is never shown")
            check(try mac.load("main")!.names[3] == newPhone.name && phone.load("main")!.names[3] == newPhone.name
                  && added.names[1] == mac.name && added.names[2] == phone.name,
                  "the new phone's name replaces the lost one's, and it learns the others'")
        }
        check(mac.stored.roster == phone.stored.roster && mac.stored.roster == added.roster
              && mac.stored.roster[3] == newPhone.pin, "all three hold the new roster")
        check([mac.stored, phone.stored, added].allSatisfy { $0.share.epoch() == epoch + 1 && $0.vaultPublicKey == key },
              "the key shares moved to the next epoch; the vault key is the same")
        check(try added.vault.toBytes() == mac.stored.vault.toBytes() && newPhone.store.isMain(added.vault),
              "the new phone holds the same vault, as its main vault")
        check(try mac.find("not the name").vault?.share.epoch() == epoch + 1, "the decoy slot took the new share too")
        let fresh = try await unlock(host: mac, guest: newPhone)
        check(await settled(fresh), "the Mac and the new phone unlock together, and the entries reach the new phone")
        check(await !fresh.guest.session.contents.entries.isEmpty, "the new phone has the vault's entries")
        fresh.lock()
        let other = try await unlock(host: newPhone, guest: phone)
        check(await settled(other), "the other phone and the new phone unlock together")
        other.lock()
        let decoyRun = try await unlock(host: mac, guest: newPhone, vault: "not the name")
        check(decoyRun.host.session.stored.isDecoy && decoyRun.guest.session.stored.isDecoy,
              "the decoy vault opens with the new phone too")
        decoyRun.lock()
        try android.store.save(lostCopy)
        check(try android.load("main")?.share.epoch() == epoch, "the lost phone still holds its old share")
        check(await thrown { _ = try await unlock(host: mac, guest: android) } != nil,
              "the lost phone can no longer unlock with the Mac")
        check(await thrown { _ = try await unlock(host: phone, guest: android) } != nil, "nor with the other phone")

        print("-- add device, hosted by a phone: the Mac scans, a new phone replaces phone 2")
        let phoneCopy = phone.stored!
        let third = Device("Test Third Phone")
        let id2 = try await addDevice(host: newPhone, typed: "main", survivor: mac, newPhone: third)
        try mac.reload()
        let host3 = try newPhone.load("main")!
        let got2 = try third.load("main")!
        check(id2 == 2 && got2.deviceId == 2 && host3.deviceId == 3, "the new phone took id 2 from a phone-hosted run")
        check(mac.stored.roster == host3.roster && got2.roster == host3.roster
              && host3.roster[2] == third.pin && host3.roster[1] == mac.pin,
              "the phone host, the Mac and the new phone hold the same roster")
        check([mac.stored, host3, got2].allSatisfy { $0.share.epoch() == epoch + 2 && $0.vaultPublicKey == key },
              "a phone-hosted run moves the shares on once more, same vault key")
        let mt = try await unlock(host: mac, guest: third)
        check(await settled(mt), "the Mac and the newest phone unlock together")
        mt.lock()
        try phone.store.save(phoneCopy)
        check(await thrown { _ = try await unlock(host: mac, guest: phone) } != nil, "the replaced phone can no longer unlock")

        print("-- add device: two phones replace a lost Mac; the new Mac scans in")
        let macCopy = mac.stored!
        let newMac = Device("Test New Mac")
        let id1 = try await addDevice(host: third, typed: "main", survivor: newPhone, newPhone: newMac)
        let m = try newMac.load("main")!
        let p2 = try third.load("main")!
        let p3 = try newPhone.load("main")!
        check(id1 == 1 && m.deviceId == 1, "the new Mac took id 1")
        check(m.roster == p2.roster && m.roster == p3.roster && m.roster[1] == newMac.pin,
              "all three hold the roster with the new Mac")
        check([m, p2, p3].allSatisfy { $0.share.epoch() == epoch + 3 && $0.vaultPublicKey == key },
              "the Mac's replacement keeps the vault key")
        let nm = try await unlock(host: newMac, guest: newPhone)
        check(await settled(nm), "the new Mac unlocks with a phone, and gets the entries")
        check(await !nm.host.session.contents.entries.isEmpty, "the new Mac has the vault's entries")
        nm.lock()
        try mac.store.save(macCopy)
        check(await thrown { _ = try await unlock(host: third, guest: mac) } != nil, "the lost Mac can no longer unlock")
    }
}
