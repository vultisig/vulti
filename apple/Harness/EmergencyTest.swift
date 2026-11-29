// The emergency key (docs/APP-PROTOCOL.md "The emergency key"), with the
// real engines over the loopback: export by all three devices, recovery
// with the key and one device, the key alone, a second export, the decoy
// vault, and Add device from a device opened with the key; then the key as
// a picture: PNG with no metadata, a JPEG copy, a smaller copy, the decoy,
// and revocation. Its own three devices and vault, so it can run anywhere in
// main.swift.
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

enum EmergencyTest {
    static let pass = "copper kettle 1931"

    /// Setup of `typed` with `m` hosting, as `setup` in main.swift does it.
    static func setUp(_ m: Device, _ p: Device, _ a: Device, _ typed: String) async throws {
        let qrs = [UInt8(2): OneShot<String>(), 3: OneShot<String>()]
        var hooks = SetupHostHooks()
        hooks.showQR = { slot, q in qrs[slot]!.resolve(q) }
        let mf = try m.find(typed)
        let host = Task { try await SetupHost.run(server: loop, identity: m.identity, store: m.store, name: typed,
                                                  slot: mf.slot, decoySlot: mf.decoySlot, hooks: hooks) }
        func guest(_ d: Device, _ n: UInt8) -> Task<SetupGuest.Result, Error> {
            Task {
                let s = try splitQr(text: try await qrs[n]!.wait())
                let f = try d.find(s.vaultName)
                return try await SetupGuest.run(qr: s.qr, name: s.vaultName, slot: f.slot, decoySlot: f.decoySlot,
                                                identity: d.identity, locator: locator, hooks: SetupGuestHooks())
            }
        }
        let gp = guest(p, 2), ga = guest(a, 3)
        let (r, rp, ra) = try await withTimeout(60) { try await (host.value, gp.value, ga.value) }
        try p.store.saveSetup(rp.stored, decoy: rp.decoy)
        try a.store.saveSetup(ra.stored, decoy: ra.decoy)
        for (d, v) in [(m, r.stored), (p, rp.stored), (a, ra.stored)] { try d.store.setMain(v.vault) }
        // Two logins, saved by the Mac straight after setup.
        let d = try await UnlockedDevice.start(stored: r.stored, unlocked: r.unlocked, store: m.store, outcome: nil,
                                               quick: nil, grant: nil, onState: { _ in })
        try await d.save(EntryList.new(site: "bank.example", username: "ann", password: "pw-bank", notes: ""))
        try await d.save(EntryList.new(site: "mail.example", username: "ann", password: "pw-mail", notes: ""))
        d.lock()
        // Both phones get them.
        for g in [p, a] {
            let pair = try await unlock(host: m, guest: g, vault: typed)
            check(await settled(pair), "\(g.name) unlocks with the Mac and gets the logins")
            pair.lock()
        }
    }

    /// `host` exports from the vault opened as `typed`; `guests` scan in
    /// turn. Returns the key's text.
    static func export(host: Device, typed: String, guests: [Device], passphrase: String = pass) async throws -> String {
        guard case .qr(let text) = try await export(host: host, typed: typed, guests: guests, form: .qr(passphrase: passphrase))
        else { throw ProtocolError.unexpected("not a QR") }
        return text
    }

    /// The same, as a picture: its PNG, as Save image hands it on.
    static func exportPicture(host: Device, typed: String, guests: [Device]) async throws -> Data {
        guard case .picture(let key) = try await export(host: host, typed: typed, guests: guests, form: .picture),
              let png = PictureCodec.png(rgba: key.render(size: emergencyPictureSize()), size: Int(emergencyPictureSize()))
        else { throw ProtocolError.unexpected("not a picture") }
        return png
    }

    static func export(host: Device, typed: String, guests: [Device], form: EmergencyForm) async throws -> EmergencyExport {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let port = try await server.start()
        defer { server.stop() }
        let loc = FixedHosts(hosts: [("decoy", ep(decoyPort)), (host.name, ep(port))])
        let stored = try host.find(typed).vault!
        let qrs = [UInt8(1): OneShot<String>(), 2: OneShot<String>()]
        let h = Task {
            try await EmergencyHost.run(server: server, identity: host.identity, stored: stored, store: host.store,
                                        form: form, name: host.name,
                                        showQR: { n, q in qrs[n]!.resolve(q) })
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
            let text = try await withTimeout(60) { try await h.value }
            for s in scans { try await withTimeout(10) { try await s.value } }
            return text
        } catch {
            qrs.values.forEach { $0.fail(error) }
            for s in scans { _ = try? await withTimeout(10) { try await s.value } }
            throw error
        }
    }

    /// Recovering on `d`: passphrase, then the vault for `typed`, then the
    /// two shares unlock it here. Returns what it holds and the key's share.
    static func recover(_ d: Device, _ text: String, typed: String, passphrase: String = pass) throws
        -> (stored: StoredVault, unlocked: UnlockedVault, key: KeyShare, hosts: [String]) {
        let key = try EmergencyKeys.open(text, passphrase: passphrase)
        guard let stored = try d.find(typed).vault else { throw VaultNameError.missing }
        let (unlocked, share) = try EmergencyKeys.unlock(stored, with: key)
        let contents = try unlocked.reconcile(vault: stored.vault, log: stored.log, now: UInt64(Date().timeIntervalSince1970))
        return (stored, unlocked, share, contents.entries.map(\.host))
    }

    /// Recovering from a chosen picture (any image file): no passphrase.
    static func recover(_ d: Device, picture: Data, typed: String) throws -> [String] {
        let key = try EmergencyKeys.open(picture: picture)
        guard let stored = try d.find(typed).vault else { throw VaultNameError.missing }
        let (unlocked, _) = try EmergencyKeys.unlock(stored, with: key)
        return try unlocked.reconcile(vault: stored.vault, log: stored.log, now: UInt64(Date().timeIntervalSince1970))
            .entries.map(\.host)
    }

    /// The chunk types of a PNG file, in order.
    static func pngChunks(_ data: Data) -> [String] {
        let b = [UInt8](data)
        var out: [String] = []
        var i = 8
        while i + 8 <= b.count {
            let len = Int(b[i]) << 24 | Int(b[i + 1]) << 16 | Int(b[i + 2]) << 8 | Int(b[i + 3])
            out.append(String(bytes: b[i + 4 ..< i + 8], encoding: .ascii) ?? "?")
            i += 12 + len
        }
        return out
    }

    /// `png` re-encoded as JPEG at `quality`, scaled by `scale`, with a
    /// location and camera in its metadata (as a photo would have).
    static func jpeg(_ png: Data, quality: Double, scale: Double = 1) -> Data {
        let src = CGImageSourceCreateWithData(png as CFData, nil)!
        var image = CGImageSourceCreateImageAtIndex(src, 0, nil)!
        if scale != 1 {
            let (w, h) = (Int(Double(image.width) * scale), Int(Double(image.height) * scale))
            let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                                space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
            ctx.interpolationQuality = .high
            ctx.draw(image, in: CGRect(x: 0, y: 0, width: w, height: h))
            image = ctx.makeImage()!
        }
        let out = NSMutableData()
        let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil)!
        let props: [CFString: Any] = [kCGImageDestinationLossyCompressionQuality: quality,
                                      kCGImagePropertyGPSDictionary: [kCGImagePropertyGPSLatitude: 51.5,
                                                                      kCGImagePropertyGPSLatitudeRef: "N"],
                                      kCGImagePropertyTIFFDictionary: [kCGImagePropertyTIFFModel: "Test Camera"]]
        CGImageDestinationAddImage(dest, image, props as CFDictionary)
        CGImageDestinationFinalize(dest)
        return out as Data
    }

    static func noKey(_ f: () throws -> Any) -> Bool {
        do { _ = try f(); return false } catch {
            return (error as? EmergencyError) == .noKeyInPicture && FailureText.describe(error) == "This picture doesn't open a vault"
        }
    }

    static func epochs(_ ds: [Device], _ typed: String = "family vault") throws -> [UInt32] {
        try ds.map { try $0.load(typed)!.share.epoch() }
    }

    static func replaced(_ f: () throws -> Any) -> Bool {
        do { _ = try f(); return false } catch { return (error as? EmergencyError) == .replaced }
    }

    static func run() async throws {
        print("-- emergency key: export, recover with one device, revoke, decoy, add devices")
        let m = Device("Em Mac"), p = Device("Em Phone"), a = Device("Em Android")
        try await setUp(m, p, a, "family vault")
        let start = try epochs([m, p, a])
        check(Set(start) == [0], "a new vault, at epoch 0")

        // A passphrase that is the vault's name, or too short, stops the export before any QR.
        for (bad, why) in [("  Family  Vault ", "Use something other than the vault's name"), ("short", "At least 8 characters")] {
            do { _ = try await export(host: m, typed: "family vault", guests: [p, a], passphrase: bad); check(false, "bad passphrase") }
            catch { check(FailureText.describe(error) == why, "the passphrase \"\(bad)\" is refused: \(why)") }
        }
        check(try epochs([m, p, a]) == start, "and nothing changed")

        // Export: all three reshare to 1, 2, 3 and the key.
        let key1 = try await export(host: m, typed: "family vault", guests: [p, a])
        check(isEmergencyKey(text: key1) && key1.count == 172, "the export gives a \(key1.count)-character key")
        check(try epochs([m, p, a]) == [1, 1, 1], "all three moved to the next epoch")
        check(try Set([m, p, a].map { try $0.load("family vault")!.vaultPublicKey }).count == 1, "with the same vault key")
        check(try m.find("not the name").vault?.share.epoch() == 1 && p.find("not the name").vault?.share.epoch() == 1,
              "the decoy slots took the new shares too")
        let pair = try await unlock(host: p, guest: a, vault: "family vault")
        check(await settled(pair), "the devices still unlock together")
        pair.lock()

        // Recover with the key and any one device.
        for d in [m, p, a] {
            let r = try recover(d, key1, typed: "family vault")
            check(!r.stored.isDecoy && r.hosts == ["bank.example", "mail.example"] && r.key.deviceId() == 4,
                  "the key and \(d.name) alone open the vault with its logins: \(r.hosts)")
        }
        let wrong = try recover(a, key1, typed: "not the name")
        check(wrong.stored.isDecoy && wrong.hosts.isEmpty, "a wrong name opens the decoy vault, as anywhere")

        // The key alone, a wrong passphrase, a device with no vault.
        do {
            let k = try EmergencyKeys.open(key1, passphrase: pass).shareFor(own: try p.load("family vault")!.share)
            let v = try p.load("family vault")!.vault
            _ = try v.unlock(publicShares: try k.publicShares(), partials: [try k.partialUnlock(challenge: try v.unlockChallenge())])
            check(false, "the key alone must not unlock")
        } catch VultiError.NotEnoughDevices {
            check(true, "the key alone does not open the vault")
        }
        do { _ = try recover(p, key1, typed: "family vault", passphrase: "copper kettle 1932"); check(false, "wrong passphrase") }
        catch { check((error as? EmergencyError) == .wrongPassphrase && FailureText.describe(error) == "Wrong passphrase",
                      "a wrong passphrase says \"Wrong passphrase\"") }
        do { _ = try recover(Device("Em Stranger"), key1, typed: "family vault"); check(false, "no vault") }
        catch { check((error as? VaultNameError) == .missing, "a device with no vault opens nothing with it") }

        // The decoy vault: the same steps, nothing saved, a key of the same look that opens nothing.
        let fake = try await export(host: p, typed: "not the name", guests: [m, a])
        check(fake.count == key1.count && isEmergencyKey(text: fake), "an export from the decoy vault shows a key of the same look")
        check(try epochs([m, p, a]) == [1, 1, 1] && m.find("not the name").vault?.share.epoch() == 1,
              "and saves nothing on any device")
        check(replaced { try recover(p, fake, typed: "family vault") } && replaced { try recover(m, fake, typed: "not the name") },
              "its key opens with its passphrase but opens no vault")
        check(try recover(a, key1, typed: "family vault").hosts.count == 2, "the real key still works after a decoy export")

        // A second export revokes the first.
        let key2 = try await export(host: a, typed: "family vault", guests: [p, m])
        check(try key2 != key1 && epochs([m, p, a]) == [2, 2, 2], "a second export moves every share on again")
        check([m, p, a].allSatisfy { d in replaced { try recover(d, key1, typed: "family vault") } },
              "the first key no longer opens the vault with any device")
        check(replaced { try recover(m, key1, typed: "not the name") }, "nor its decoy vault")
        check(try recover(m, key2, typed: "family vault").hosts.count == 2, "the second key does")

        // Two devices lost: the phone and the key add a new device.
        let lostMac = try m.load("family vault")!, lostAndroid = try a.load("family vault")!
        let survivor = try recover(p, key2, typed: "family vault")
        let n1 = Device("Em New Phone")
        // From the decoy vault: the same steps, then "Could not add the device".
        let inDecoy = try recover(p, key2, typed: "not the name")
        do { _ = try await addWithKey(p, inDecoy, n1); check(false, "decoy add must fail") } catch {
            check(try FailureText.describe(error) == "Could not add the device" && n1.slotFiles.isEmpty
                  && p.load("family vault")!.share.epoch() == 2, "Add device from the decoy vault saves nothing")
        }
        let id = try await addWithKey(p, survivor, n1)
        let added = try n1.load("family vault")!
        let phone = try p.load("family vault")!
        check(try id == 1 && added.deviceId == 1 && phone.roster[1] == n1.identity.publicKey() && added.roster == phone.roster,
              "with the key, the new device took id 1 and both hold the new roster")
        check(added.share.epoch() == 3 && phone.share.epoch() == 3 && added.vaultPublicKey == phone.vaultPublicKey,
              "the new set is at the next epoch, same vault key")
        check(replaced { try recover(p, key2, typed: "family vault") }, "the key is used up")
        let both = try await unlock(host: p, guest: n1, vault: "family vault")
        check(await settled(both), "the phone and the new device unlock together")
        check(await both.guest.session.contents.entries.map(\.host) == ["bank.example", "mail.example"],
              "and the logins reach the new device")
        both.lock()
        try m.store.save(lostMac)
        try a.store.save(lostAndroid)
        do { _ = try await unlock(host: p, guest: a, vault: "family vault"); check(false, "the lost Android must not unlock") }
        catch { check(true, "the lost devices can no longer unlock") }
        // The third device comes in with the normal Add device.
        let n3 = Device("Em Third")
        let id3 = try await addDevice(host: p, typed: "family vault", survivor: n1, newPhone: n3)
        let third = try await unlock(host: n3, guest: n1, vault: "family vault")
        let thirdSettled = await settled(third)
        check(id3 == 3 && thirdSettled, "Add device with the two brings in the third, which unlocks")
        third.lock()

        try await pictures(p, n1, n3, epoch: try p.load("family vault")!.share.epoch())
    }

    /// The key as a picture, on the vault's three devices `a`, `b`, `c`.
    static func pictures(_ a: Device, _ b: Device, _ c: Device, epoch: UInt32) async throws {
        print("-- emergency key as a picture")
        let png = try await exportPicture(host: a, typed: "family vault", guests: [b, c])
        check(try epochs([a, b, c]) == [epoch + 1, epoch + 1, epoch + 1], "a picture export moves every share on, like the QR")
        let chunks = pngChunks(png)
        check(chunks.first == "IHDR" && chunks.last == "IEND"
              && Set(chunks).isSubset(of: PictureCodec.keptChunks),
              "the PNG holds pixels and colour only, no metadata: \(Set(chunks).sorted())")
        let decoded = PictureCodec.rgba(from: png)
        check(decoded?.width == Int(emergencyPictureSize()) && decoded?.height == Int(emergencyPictureSize()),
              "it decodes at \(emergencyPictureSize()) pixels square")
        for d in [a, b, c] {
            check(try recover(d, picture: png, typed: "family vault") == ["bank.example", "mail.example"],
                  "the picture and \(d.name) alone open the vault, with no passphrase")
        }
        let jpg = jpeg(png, quality: 0.7)
        check(try recover(b, picture: jpg, typed: "family vault").count == 2, "a JPEG copy at quality 0.7 opens it too")
        let small = jpeg(png, quality: 0.6, scale: 0.45)
        check(try recover(c, picture: small, typed: "family vault").count == 2, "and a JPEG copy at 45% size")
        let exif = CGImageSourceCopyPropertiesAtIndex(CGImageSourceCreateWithData(jpg as CFData, nil)!, 0, nil) as? [CFString: Any]
        check(exif?[kCGImagePropertyGPSDictionary] != nil, "(that JPEG carries a location, like a photo)")
        check(try recover(a, picture: png, typed: "not the name").isEmpty, "with a wrong name it opens the empty decoy vault, as the QR does")

        // An image with no key in it, and something that is not an image.
        var gradient = [UInt8](repeating: 255, count: 600 * 600 * 4)
        for i in 0 ..< 600 * 600 {
            let (x, y) = (i % 600, i / 600)
            gradient[i * 4] = UInt8(x * 255 / 600)
            gradient[i * 4 + 1] = UInt8(y * 255 / 600)
            gradient[i * 4 + 2] = 90
        }
        let plain = PictureCodec.png(rgba: Data(gradient), size: 600)!
        check(noKey { try recover(a, picture: plain, typed: "family vault") }, "an image with no key says \"This picture doesn't open a vault\"")
        check(noKey { try recover(a, picture: Data("not an image".utf8), typed: "family vault") }, "so does a file that is not an image")

        // The decoy vault: the same screens, a picture that opens nothing.
        let fake = try await exportPicture(host: b, typed: "not the name", guests: [a, c])
        check(try epochs([a, b, c]) == [epoch + 1, epoch + 1, epoch + 1], "a picture from the decoy vault saves nothing")
        check(replaced { try recover(a, picture: fake, typed: "family vault") } && replaced { try recover(c, picture: fake, typed: "not the name") },
              "its picture reads as a key and opens no vault")

        // A second export (as a QR) revokes the picture.
        _ = try await export(host: c, typed: "family vault", guests: [a, b])
        check([a, b, c].allSatisfy { d in replaced { try recover(d, picture: png, typed: "family vault") } },
              "a second export revokes the picture")
    }

    /// Add device on `d`, opened with the key (`r`); `newDevice` scans.
    static func addWithKey(_ d: Device, _ r: (stored: StoredVault, unlocked: UnlockedVault, key: KeyShare, hosts: [String]),
                           _ newDevice: Device) async throws -> UInt8 {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let port = try await server.start()
        defer { server.stop() }
        let loc = FixedHosts(hosts: [("host", ep(port))])
        let decoyVault = try r.unlocked.reconcile(vault: r.stored.vault, log: r.stored.log,
                                                  now: UInt64(Date().timeIntervalSince1970)).decoy?.vault
        let qr = OneShot<String>()
        let host = Task {
            try await AddDeviceHost.runWithEmergencyKey(server: server, identity: d.identity, stored: r.stored,
                                                        emergency: r.key, store: d.store, decoyVault: decoyVault,
                                                        showQR: { qr.resolve($0) })
        }
        let join = Task {
            let s = try splitQr(text: try await qr.wait())
            let f = try newDevice.find(s.vaultName)
            guard f.vault == nil else { throw VaultNameError.alreadySetUp }
            let v = try await AddDeviceGuest.join(qr: s.qr, name: s.vaultName, slot: f.slot, decoySlot: f.decoySlot,
                                                  store: newDevice.store, identity: newDevice.identity, locator: loc)
            try newDevice.store.setMain(v.vault)
        }
        do {
            let id = try await withTimeout(30) { try await host.value }
            try await withTimeout(10) { try await join.value }
            return id
        } catch {
            _ = try? await withTimeout(10) { try await join.value }
            throw error
        }
    }
}
