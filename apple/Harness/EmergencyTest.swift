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

    /// Setup of `typed` with `m` hosting; the Mac saves two logins and both
    /// phones get them.
    static func setUp(_ m: Device, _ p: Device, _ a: Device, _ typed: String) async throws {
        let r = try await VultiHarness.setUp(typed, host: m, guests: [p, a]).host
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
        guard case .qr(let text) = try await exportKey(host: host, typed: typed, guests: guests, form: .qr(passphrase: passphrase)).key
        else { throw ProtocolError.unexpected("not a QR") }
        return text
    }

    /// The same, as a picture: its PNG, as Save image hands it on.
    static func exportPicture(host: Device, typed: String, guests: [Device]) async throws -> Data {
        guard case .picture(let key) = try await exportKey(host: host, typed: typed, guests: guests, form: .picture).key
        else { throw ProtocolError.unexpected("not a picture") }
        return try hiddenPNG(key)
    }

    /// `key` hidden in a gallery picture, as the picture screen makes it,
    /// as the PNG Save image hands on.
    static func hiddenPNG(_ key: HiddenPicture, gallery index: Int = 1) throws -> Data {
        let (w, h) = (1024, 768)
        let m = try key.hide(rgba: emergencyGalleryPicture(index: UInt32(index), width: UInt32(w), height: UInt32(h)),
                             width: UInt32(w), height: UInt32(h))
        guard let image = PictureCodec.image(rgba: m.rgba, width: Int(m.width), height: Int(m.height)),
              let png = PictureCodec.png(image) else { throw ProtocolError.unexpected("no PNG") }
        return png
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
            let refused = await thrown { _ = try await export(host: m, typed: "family vault", guests: [p, a], passphrase: bad) }
            check(refused.map(FailureText.describe) == why, "the passphrase \"\(bad)\" is refused: \(why)")
        }
        check(try epochs([m, p, a]) == start, "and nothing changed")

        // Export: all three reshare to 1, 2, 3 and the key.
        let key1 = try await export(host: m, typed: "family vault", guests: [p, a])
        check(isEmergencyKey(text: key1) && key1.count == 332, "the export gives a \(key1.count)-character key")
        let openedExport = lastOpened.value ?? []
        check(openedExport.count == 3 && openedExport.allSatisfy { $0?.name == "family vault" && $0?.isDecoy == false && $0?.entries.count == 2 },
              "every device ends with the vault open, with its logins (\(openedExport))")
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
        let alone = await thrown {
            let k = try EmergencyKeys.open(key1, passphrase: pass).shareFor(own: try p.load("family vault")!.share)
            let v = try p.load("family vault")!.vault
            _ = try v.unlock(publicShares: try k.publicShares(), partials: [try k.partialUnlock(challenge: try v.unlockChallenge())])
        }
        var notEnough = false
        if case VultiError.NotEnoughDevices? = alone { notEnough = true }
        check(notEnough, "the key alone does not open the vault")
        let wrongPass = await thrown { _ = try recover(p, key1, typed: "family vault", passphrase: "copper kettle 1932") }
        check(wrongPass as? EmergencyError == .wrongPassphrase && wrongPass.map(FailureText.describe) == "Wrong passphrase",
              "a wrong passphrase says \"Wrong passphrase\"")
        let noVault = await thrown { _ = try recover(Device("Em Stranger"), key1, typed: "family vault") }
        check(noVault as? VaultNameError == .missing, "a device with no vault opens nothing with it")

        // The decoy vault: the same steps, nothing saved, a key of the same look that opens nothing.
        let fake = try await export(host: p, typed: "not the name", guests: [m, a])
        check(fake.count == key1.count && isEmergencyKey(text: fake), "an export from the decoy vault shows a key of the same look")
        let openedDecoy = lastOpened.value ?? []
        check(openedDecoy.count == 3 && openedDecoy.allSatisfy { $0?.name == "not the name" && $0?.isDecoy == true },
              "and every device ends with the decoy vault open, as with the real one (\(openedDecoy))")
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
        let decoyAdd = await thrown { _ = try await addWithKey(p, inDecoy, n1) }
        check(try decoyAdd.map(FailureText.describe) == "Could not add the device" && n1.slotFiles.isEmpty
              && p.load("family vault")!.share.epoch() == 2, "Add device from the decoy vault saves nothing")
        let id = try await addWithKey(p, survivor, n1)
        // The key stands in for the other device: the new device counts two steps, itself last.
        let steps = lastSteps.value ?? []
        check(steps.count == 2 && steps.allSatisfy { $0.state == .done } && steps.last?.detail == "Added",
              "with the key, the new device shows two steps and both end done (\(steps))")
        let added = try n1.load("family vault")!
        let phone = try p.load("family vault")!
        check(id == 1 && added.deviceId == 1 && phone.roster[1] == n1.pin && added.roster == phone.roster,
              "with the key, the new device took id 1 and both hold the new roster")
        let openedWithKey = lastOpened.value ?? []
        check(openedWithKey.count == 2 && openedWithKey.allSatisfy { $0?.name == "family vault" && $0?.entries.count == 2 },
              "Add device with the key: both end with the vault open, the new device with its logins (\(openedWithKey))")
        check(added.share.epoch() == 3 && phone.share.epoch() == 3 && added.vaultPublicKey == phone.vaultPublicKey,
              "the new set is at the next epoch, same vault key")
        check(replaced { try recover(p, key2, typed: "family vault") }, "the key is used up")
        let both = try await unlock(host: p, guest: n1, vault: "family vault")
        check(await settled(both), "the phone and the new device unlock together")
        check(await both.guest.session.contents.entries.map(\.host) == ["bank.example", "mail.example"],
              "and the logins reach the new device")
        both.lock()
        try m.putBack(lostMac)
        try a.putBack(lostAndroid)
        check(await thrown { _ = try await unlock(host: p, guest: a, vault: "family vault") } != nil,
              "the lost devices can no longer unlock")
        // Shares of two key changes: each side names the other, not a raw error.
        let (hostError, guestError) = try await unlockErrors(host: p, guest: a, vault: "family vault")
        let hostLine = hostError.map(FailureText.describe) ?? "", guestLine = guestError.map(FailureText.describe) ?? ""
        print("      host: \(hostLine)\n      guest: \(guestLine)")
        check(hostError as? UnlockError == .outOfStep(a.name) && guestError as? UnlockError == .outOfStep(p.name)
              && hostLine.hasPrefix("\(a.name) and this device are out of step") && hostLine.contains("Add device"),
              "an unlock with a device of another key change names it on both sides")
        // The third device comes in with the normal Add device.
        let n3 = Device("Em Third")
        let id3 = try await addDevice(host: p, typed: "family vault", survivor: n1, newPhone: n3)
        let openedAdd = lastOpened.value ?? []
        check(openedAdd.count == 3 && openedAdd.allSatisfy { $0?.name == "family vault" && $0?.isDecoy == false && $0?.entries.count == 2 },
              "Add device: all three end with the vault open, the new one with the logins (\(openedAdd))")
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
        check(decoded?.width == 2048 && decoded?.height == 1536,
              "it decodes at 2048 pixels on its long side, the chosen picture's shape")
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

        try await live(a, b, c)
    }

    /// The picture on every device (docs/APP-PROTOCOL.md "The picture on
    /// every device"), with `a` hosting: a guest makes the picture, the
    /// others drop the key; a closed connection; the decoy's messages.
    static func live(_ a: Device, _ b: Device, _ c: Device) async throws {
        print("-- emergency key as a picture, on every device")
        let typed = "family vault"

        /// `b` (a guest) makes the picture; then the host's key screens end.
        /// The events on the host, `b` and `c`, and `b`'s picture.
        func guestMakes(_ typed: String) async throws -> (events: [[PictureKeyLink.Event]], png: Data) {
            let x = try await exportKeyLive(host: a, typed: typed, guests: [b, c], form: .picture)
            let host = x.made.link!, lb = x.guests[0].link!, lc = x.guests[1].link!
            let ea = LinkEvents(host), eb = LinkEvents(lb), ec = LinkEvents(lc)
            guard let png = try makePicture(on: lb) else { throw ProtocolError.unexpected("no picture") }
            let made = PictureKeyLink.Event.made(by: b.name, dropped: true)
            let got1 = PictureKeyLink.Event.picture(by: b.name, n: 1)
            let pieces = PictureKeyLink.pieces(png, by: b.name, n: 1)
            let reached = await eventually { ea.seen == [made, got1] && ec.seen == [made, got1] }
            check(reached && eb.seen.isEmpty,
                  "picture_made, then the picture in \(pieces.count) pieces, from a guest (\(b.name)) reach the host and, passed on by it, the other guest")
            check(pieces.count > 1 && host.received?.png == png && lc.received?.png == png && lb.received == nil
                  && host.received?.by == b.name && lc.received?.n == 1,
                  "each gets the maker's PNG whole, byte for byte; it checks against its picture key and is shown: \"\(PictureKeyLink.Copy.shownFrom(b.name))\"")
            check(host.key == nil && lc.key == nil && lb.key != nil && host.madeOn == b.name && lc.madeOn == b.name,
                  "the host and the other guest, with no picture made, drop the picture key: \"\(PictureKeyLink.Copy.madeOn(b.name))\"")
            check(try makePicture(on: lc) == nil && makePicture(on: host) == nil, "and can no longer make a picture")
            let all1 = await eventually { [ea, eb, ec].allSatisfy { $0.everywhere == [1] } && [host, lb, lc].allSatisfy(\.settled) }
            check(all1, "every device has picture 1 (picture_got to the host, picture_everywhere from it): Done shows on each")
            // Choose another picture on the maker: picture 2 replaces the first everywhere.
            guard let png2 = try makePicture(on: lb, gallery: 2) else { throw ProtocolError.unexpected("no second picture") }
            let got2 = PictureKeyLink.Event.picture(by: b.name, n: 2)
            let replaced = await eventually { ea.seen == [made, got1, got2] && ec.seen == [made, got1, got2] }
            check(replaced && png2 != png && host.received?.png == png2 && lc.received?.png == png2 && lc.received?.n == 2,
                  "the guest that made it keeps the key: Choose another picture sends picture 2, which replaces the first on the others")
            let all2 = await eventually { [ea, eb, ec].allSatisfy { $0.everywhere == [1, 2] } && [host, lb, lc].allSatisfy(\.settled) }
            check(all2, "and Done waits again until every device has picture 2")
            // Pictures that are dropped: out of order, a repeated piece, a
            // corrupt piece, and a whole picture of another key.
            let p3 = PictureKeyLink.pieces(png, by: b.name, n: 3)
            lb.sendRaw(p3[1])
            p3.forEach(lb.sendRaw)
            let p4 = PictureKeyLink.pieces(png, by: b.name, n: 4)
            lb.sendRaw(p4[0])
            lb.sendRaw(p4[0])
            var p5 = PictureKeyLink.pieces(png, by: b.name, n: 5)
            p5[1]["data"] = "not base64!"
            p5.forEach(lb.sendRaw)
            PictureKeyLink.pieces(try hiddenPNG(HiddenPicture()), by: b.name, n: 6).forEach(lb.sendRaw)
            let bad: [PictureKeyLink.Event] = (3 ... 6).map { .pictureDropped(by: b.name, n: $0) }
            let dropped = await eventually { ea.seen == [made, got1, got2] + bad && ec.seen == [made, got1, got2] + bad }
            check(dropped && host.received?.n == 2 && lc.received?.png == png2,
                  "a picture whose pieces come out of order, repeat, are corrupt, or that is another key's, is dropped; picture 2 stays")
            // The host's key screens end: it closes every connection.
            host.end()
            let closed = await eventually { eb.seen == [.closed(made: true)] && ec.seen == [made, got1, got2] + bad + [.closed(made: false)] }
            check(closed && lb.key == nil && lb.closed && lc.closed,
                  "the host's key screens end: its connections close, and the guest that made the picture drops the key too")
            check(host.received == nil && lc.received?.n == 2, "live only: the host dropped the picture with its key screens; the guest still shows it")
            check(try makePicture(on: lb) == nil, "nothing more is made once the connection closed")
            lb.end()
            lc.end()
            check(lc.received == nil, "and drops it when its own key screens end")
            return ([ea.seen, eb.seen, ec.seen], png)
        }

        /// `a` (the host) makes the picture; both guests receive it.
        func hostMakes(_ typed: String) async throws -> [[PictureKeyLink.Event]] {
            let x = try await exportKeyLive(host: a, typed: typed, guests: [b, c], form: .picture)
            let host = x.made.link!, lb = x.guests[0].link!, lc = x.guests[1].link!
            let ea = LinkEvents(host), eb = LinkEvents(lb), ec = LinkEvents(lc)
            guard let png = try makePicture(on: host) else { throw ProtocolError.unexpected("no picture") }
            let made = PictureKeyLink.Event.made(by: a.name, dropped: true)
            let got = PictureKeyLink.Event.picture(by: a.name, n: 1)
            let reached = await eventually { eb.seen == [made, got] && ec.seen == [made, got] }
            check(reached && ea.seen.isEmpty && lb.received?.png == png && lc.received?.png == png && host.received == nil,
                  "\(typed): the host makes the picture; both guests receive it whole and show it")
            guard let png2 = try makePicture(on: host, gallery: 3) else { throw ProtocolError.unexpected("no second picture") }
            let got2 = PictureKeyLink.Event.picture(by: a.name, n: 2)
            let replaced = await eventually { eb.seen == [made, got, got2] && ec.seen == [made, got, got2] }
            check(replaced && lb.received?.png == png2 && lc.received?.png == png2, "\(typed): the host's second picture replaces it")
            let all2 = await eventually { [ea, eb, ec].allSatisfy { $0.everywhere.last == 2 } && [host, lb, lc].allSatisfy(\.settled) }
            check(all2, "\(typed): Done shows on every device once both guests have picture 2")
            host.end()
            _ = await eventually { lb.closed && lc.closed }
            lb.end()
            lc.end()
            return [ea.seen, eb.seen, ec.seen]
        }

        let real = try await guestMakes(typed)
        for d in [a, b, c] {
            check(try recover(d, picture: real.png, typed: typed).count == 2, "the picture made on the guest and \(d.name) open the vault")
        }

        // No picture made anywhere: the host's key screens end first.
        let y = try await exportKeyLive(host: c, typed: typed, guests: [a, b], form: .picture)
        let e1 = LinkEvents(y.guests[0].link), e2 = LinkEvents(y.guests[1].link)
        y.made.link!.end()
        let both = await eventually { e1.seen == [.closed(made: false)] && e2.seen == [.closed(made: false)] }
        let gl = y.guests[0].link!
        check(both && gl.key == nil && y.guests[1].link!.key == nil,
              "the host's connections close with no picture made: each guest drops the key")
        check(PictureKeyLink.Copy.noPicture == "No picture was made here"
              && PictureKeyLink.Copy.makeItOn(host: gl.hostName, setup: false) == "Make it on \(c.name), or export the emergency key again",
              "and shows \"\(PictureKeyLink.Copy.noPicture)\" / \"\(PictureKeyLink.Copy.makeItOn(host: gl.hostName, setup: false))\"")
        y.guests.forEach { $0.link?.end() }
        check(try Set(epochs([a, b, c])).count == 1 && replaced { try recover(a, picture: real.png, typed: typed) },
              "that export still moved every share on (the guest's earlier picture is revoked)")

        // The decoy vault: the same messages, in the same order; its picture opens nothing.
        let before = try epochs([a, b, c])
        let fake = try await guestMakes("not the name")
        check(fake.events == real.events, "in the decoy vault every device sees the same messages: \(fake.events.map(\.count))")
        check(try epochs([a, b, c]) == before && replaced { try recover(c, picture: fake.png, typed: typed) },
              "and nothing is saved; its picture opens no vault")

        // The host makes the picture: it goes straight to each guest.
        let hostReal = try await hostMakes(typed)
        let hostFake = try await hostMakes("not the name")
        check(hostFake == hostReal, "the decoy vault's picture from the host runs the same messages")
    }

    /// Add device on `d`, opened with the key (`r`); `newDevice` scans.
    /// Returns the new device's id; for a one-device vault, the new key as
    /// the host and the new device each have it.
    static func addWithKey(_ d: Device, _ r: (stored: StoredVault, unlocked: UnlockedVault, key: KeyShare, hosts: [String]),
                           _ newDevice: Device) async throws -> UInt8 {
        try await addWithKeyShown(d, r, newDevice).id
    }

    /// `holding`: as the app, a device that holds something under the name
    /// goes in with it (a rejoin, which a host with the key never is).
    static func addWithKeyShown(_ d: Device, _ r: (stored: StoredVault, unlocked: UnlockedVault, key: KeyShare, hosts: [String]),
                                _ newDevice: Device, holding: Bool = false) async throws -> (id: UInt8, hostKey: KeyShare?, guestKey: KeyShare?) {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let port = try await server.start()
        defer { server.stop() }
        let loc = FixedHosts(hosts: [("host", ep(port))])
        let decoyVault = try r.unlocked.reconcile(vault: r.stored.vault, log: r.stored.log,
                                                  now: UInt64(Date().timeIntervalSince1970)).decoy?.vault
        let qr = OneShot<String>()
        let shown = OneShot<KeyShare>()
        let host = Task {
            try await AddDeviceHost.runWithEmergencyKey(server: server, identity: d.identity, stored: r.stored,
                                                        emergency: r.key, store: d.store, decoyVault: decoyVault,
                                                        showQR: { qr.resolve($0) })
        }
        let join = Task {
            let s = try splitQr(text: try await qr.wait())
            let f = try newDevice.find(s.vaultName)
            guard holding || f.vault == nil else { throw VaultNameError.alreadySetUp }
            var hooks = AddDeviceGuest.NewPhoneHooks()
            hooks.key = { shown.resolve($0) }
            let opened = Box<Reopened>()
            hooks.opened = { opened.value = $0 }
            hooks.progress = { lastSteps.value = $0.steps }
            let v = try await AddDeviceGuest.join(qr: s.qr, name: s.vaultName, slot: f.slot, decoySlot: f.decoySlot,
                                                  store: newDevice.store, identity: newDevice.identity, locator: loc,
                                                  existing: f.vault, hooks: hooks)
            if !newDevice.store.hasVault { try newDevice.store.setVault(v.vault) }
            return openedView(opened.value)
        }
        do {
            let added = try await withTimeout(30) { try await host.value }
            let guestOpened = try await withTimeout(10) { try await join.value }
            lastOpened.value = [openedView(added.opened), guestOpened]
            return (added.id, added.key, shown.value)
        } catch {
            _ = try? await withTimeout(10) { try await join.value }
            throw error
        }
    }
}

/// A key change cut short (docs/APP-PROTOCOL.md "Exporting", "Adding a
/// device"): the share from before it is kept until the others confirm,
/// unlocks fall back to it, and a device left behind rejoins with Add
/// device. Its own devices and vault. In the same file as EmergencyTest:
/// it runs on its exports.
enum KeyChangeTest {
    static let typed = "step vault", other = "not the name"

    /// A device's vault and decoy vault as stored, to put back later.
    struct Snap {
        let real: StoredVault
        let decoy: StoredVault?
    }
    static func snap(_ d: Device) throws -> Snap { Snap(real: try d.load(typed)!, decoy: try d.find(other).vault) }
    static func put(_ d: Device, _ s: Snap) throws {
        try d.putBack(s.real)
        if let decoy = s.decoy { try d.putBack(decoy) }
    }

    /// Who `d` still waits for, by its previous share: nil with none kept.
    /// [255] if the decoy vault's slot does not hold the same.
    static func pending(_ d: Device) throws -> [UInt8]? {
        let real = try d.load(typed)!, decoy = try d.find(other).vault
        let (r, c) = (real.prev.kept, decoy?.prev.kept)
        guard r?.pending == c?.pending, r?.share.epoch() == c?.share.epoch(), decoy?.share.epoch() == real.share.epoch(),
              r.map({ $0.share.epoch() + 1 == real.share.epoch() }) ?? true else { return [255] }
        return r?.pending.sorted()
    }
    static func epochs(_ ds: [Device]) throws -> [UInt32] { try EmergencyTest.epochs(ds, typed) }

    /// What the commit of a key change writes on `d`: from `before` to the
    /// share in `after`, still waiting for `waiting`. As `EmergencyHost` and
    /// `EmergencyGuest` save it; nothing after the commit has happened.
    static func commit(_ d: Device, from before: Snap, to after: Snap, waiting: Set<UInt8>) throws {
        try put(d, before)
        try d.store.reshared(try d.load(typed)!, share: after.real.share, roster: after.real.roster, pending: waiting)
    }

    /// `h` shows the code, `g` scans: both open the vault and agree. What
    /// each side said of the other being a key change behind.
    static func opens(_ h: Device, _ g: Device, vault: String = typed) async throws -> (ok: Bool, host: Bool, guest: Bool) {
        let pair = try await unlock(host: h, guest: g, vault: vault)
        let ok = await settled(pair)
        pair.lock()
        return (ok, pair.hostSaysBehind, pair.guestSaysBehind)
    }

    static func run() async throws {
        print("-- key change: the previous share, unlocks with a device left behind, rejoining")
        let m = Device("Kc Mac"), p = Device("Kc Phone"), a = Device("Kc Android")
        try await EmergencyTest.setUp(m, p, a, typed)
        let all = [m, p, a]
        let e = try epochs(all)[0]
        check(try all.allSatisfy { try pending($0) == nil }, "after setup no device keeps a previous share")
        let s0 = try all.map(snap)

        // A clean export: nothing is kept afterwards.
        _ = try await EmergencyTest.export(host: m, typed: typed, guests: [p, a])
        check(try epochs(all) == [e + 1, e + 1, e + 1] && all.allSatisfy { try pending($0) == nil },
              "a clean export: no previous share on the host (both guests said saved) or on the guests (the host said done)")
        let s1 = try all.map(snap)

        // The host cancelled right after the commit: every device saved,
        // nobody heard of the others.
        try commit(m, from: s0[0], to: s1[0], waiting: [2, 3])
        try commit(p, from: s0[1], to: s1[1], waiting: [1, 3])
        try commit(a, from: s0[2], to: s1[2], waiting: [1, 2])
        check(try pending(m) == [2, 3] && pending(p) == [1, 3] && pending(a) == [1, 2] && epochs(all) == [e + 1, e + 1, e + 1],
              "an export cut off at the commit: each device keeps its previous share, waiting for the other two, in its vault's slot and its decoy's")
        var r = try await opens(m, p)
        check(try r.ok && !r.host && !r.guest && (pending(m) == [3] && pending(p) == [3] && pending(a) == [1, 2]),
              "two of them unlock at the new key: each stops waiting for the other, and still keeps the share for the third")
        // The open vault's own saves (its copy from before the unlock) change nothing in that.
        let pair = try await unlock(host: a, guest: m, vault: typed)
        var ok = await settled(pair)
        try await pair.host.save(EntryList.new(site: "late.example", username: "ann", password: "pw-late", notes: ""))
        ok = await settled(pair) && ok
        pair.lock()
        check(try ok && (pending(m) == nil && pending(a) == [2]),
              "the third with the host: the host waits for nobody and its previous share is gone; a login saved meanwhile keeps the third's as it is")
        // The last device confirmed, with a copy of the vault from before still around (as an open vault holds one).
        let held = try a.load(typed)!
        let copy = held
        a.store.confirmed([2], epoch: e + 1, in: held)
        let gone = try pending(a) == nil
        try a.store.save(copy)
        check(try gone && (pending(a) == nil && a.load(typed)!.share.epoch() == e + 1),
              "with nobody left to wait for the previous share goes, and a copy of the vault from before, saved later, does not bring it back")
        r = try await opens(p, a)
        check(try r.ok && (all.allSatisfy { try pending($0) == nil }),
              "every pair unlocked: the previous share is gone from all three")

        // A real run that one guest cannot save in (its slots are read-only):
        // it stays a key change behind and holds no previous share; the
        // host hears "saved" from the other guest only, and that guest no "done".
        let slots = a.dir.appendingPathComponent("slots").path
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: slots)
        let cut = try await exportKeyLive(host: m, typed: typed, guests: [p, a], form: .qr(passphrase: EmergencyTest.pass))
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: slots)
        var cutText = ""
        if case .qr(let t) = cut.made.key { cutText = t }
        check(try cut.made.notConfirmed == a.name && epochs(all) == [e + 2, e + 2, e + 1]
              && cut.made.notConfirmedLine == "\(a.name) did not confirm the new code. Bring it back with Add device"
              && EmergencyMade.notConfirmedLine("X", picture: true) == "X did not confirm the new key. Bring it back with Add device",
              "an export one guest could not save: the host names the device that did not confirm; the other two hold the new key")
        let cutOpens = (try? EmergencyTest.recover(m, cutText, typed: typed).hosts.sorted()) ?? []
        check(cutOpens == ["bank.example", "late.example", "mail.example"] && cut.guests.count == 1 && {
                  if case .qr(let t) = cut.guests[0].key { return t == cutText }
                  return false
              }(),
              "the run still gives the code it made: it opens the vault with the host's new share, and the guest that saved shows it too")
        check(try pending(m) == [3] && pending(p) == [1, 3] && pending(a) == nil,
              "the host keeps its previous share for that device alone, the guest that saved for both others, the one left behind none")
        r = try await opens(m, a)
        check(r.ok && r.host && !r.guest, "the host shows its code to the device left behind: it unlocks from its previous share, and knows that device is behind")
        r = try await opens(a, m)
        check(r.ok && !r.host && r.guest, "the device left behind shows its code: the other answers from its previous share")
        r = try await opens(p, a)
        let r2 = try await opens(a, p)
        check(r.ok && r.host && r2.ok && r2.guest, "the same with the guest that saved, in both roles")
        r = try await opens(m, a, vault: other)
        check(r.ok && r.host, "and in the decoy vault")
        check(try pending(m) == [3] && pending(p) == [1, 3], "an unlock from the previous share confirms nothing")
        r = try await opens(p, m)
        check(try r.ok && !r.host && !r.guest && (pending(m) == [3] && pending(p) == [3]),
              "the two at the new key unlock as ever, and keep the share for the device left behind")
        r = try await opens(a, p)
        check(try r.ok && r.guest && (pending(p) == [3]), "which every pair still does: all three pairs unlock")

        // Rejoin: the two no longer hold the previous share, so the third
        // cannot unlock; Add device brings it back with its own data.
        for d in [m, p] { d.store.confirmed(nil, epoch: e + 2, in: try d.load(typed)!) }
        check(try pending(m) == nil && pending(p) == nil, "(the two drop their previous share)")
        let (hostError, guestError) = try await unlockErrors(host: m, guest: a, vault: typed)
        check(hostError as? UnlockError == .outOfStep(a.name) && guestError as? UnlockError == .outOfStep(m.name),
              "with no previous share kept, the device left behind cannot unlock: out of step, on both sides")
        let before = try a.load(typed)!
        let sBehind = try [m, p].map(snap)
        let id = try await addDevice(host: m, typed: typed, survivor: p, newPhone: a)
        let after = try a.load(typed)!
        check(try id == 3 && after.deviceId == before.deviceId && after.roster == m.load(typed)!.roster && after.roster[3] == a.pin,
              "Add device, hosted by the other two, takes it back under its own id")
        check(try epochs(all) == [e + 3, e + 3, e + 3] && all.allSatisfy { try pending($0) == nil }
              && after.vaultPublicKey == before.vaultPublicKey,
              "all three hold the next key and no previous share (the host's went when the other device said saved)")
        check(try after.log.toBytes() == before.log.toBytes() && !(try after.log.toBytes()).isEmpty
              && after.vault.toBytes() == before.vault.toBytes() && a.store.isVault(after.vault)
              && a.find(other).vault?.share.epoch() == e + 3,
              "it kept its records and log, and its decoy vault took the new share too")
        r = try await opens(a, m)
        let withP = try await unlock(host: p, guest: a, vault: typed)
        let settledP = await settled(withP)
        let sites = await withP.guest.session.contents.entries.map(\.host).sorted()
        withP.lock()
        check(r.ok && !r.host && !r.guest && settledP && sites == ["bank.example", "late.example", "mail.example"],
              "and unlocks with each of them again, its logins there")

        // A copy of the vault from before that key change (an open vault
        // holds one), saved now: the older share never comes back.
        try a.store.save(before)
        try m.store.save(sBehind[0].real)
        if let d = sBehind[0].decoy { try m.store.save(d) }
        check(try epochs(all) == [e + 3, e + 3, e + 3] && a.load(typed)!.roster == after.roster
              && all.allSatisfy { try pending($0) == nil },
              "a copy of the vault holding an older share, saved later, leaves the slot's newer share and roster, in the vault's slot and its decoy's")

        // Another vault under the same name, and a name that finds the
        // decoy vault: this host is in neither's roster, so neither
        // connects, and nothing changed. z is its vault's device 3.
        let x = Device("Kc Other Mac"), y = Device("Kc Other Phone"), z = Device("Kc Other Android")
        try await setUp(typed, host: x, guests: [y, z])
        let theirs = try snap(z)
        func unchanged(_ d: Device, _ was: Snap) throws -> Bool {
            let now = try snap(d)
            return try now.real.share.toBytes() == was.real.share.toBytes() && now.real.roster == was.real.roster
                && now.decoy?.share.toBytes() == was.decoy?.share.toBytes() && now.decoy?.roster == was.decoy?.roster
                && now.real.prev.kept == nil
        }
        let refused = await thrown { _ = try await addDevice(host: m, typed: typed, survivor: p, newPhone: z) }
        check(try refused as? VaultNameError == .alreadySetUp && unchanged(z, theirs)
              && (epochs(all) == [e + 3, e + 3, e + 3] && pending(m) == nil),
              "a device with a different vault of that name is still refused: \"Already set up\", and no device changed")
        let strange = try await addDeviceRun(host: m, typed: typed, survivor: p, newPhone: z)
        let strangeDecoy = try await addDeviceRun(host: m, typed: other, survivor: p, newPhone: z)
        check(try strange.newError as? VaultNameError == .alreadySetUp && !strange.assigned && !strange.hostWorking
              && strange.refusal == strangeDecoy.refusal && strange.hostSaw == strangeDecoy.hostSaw && unchanged(z, theirs),
              "a host that is not in the stored roster is refused before any connection, the same whether the name finds the vault or the decoy")

        // The same two with a host they know: both run to step 7 (the new
        // share made, no `ready` sent) and end the same way, nothing saved.
        // The decoy vault: this vault's own host shows the code from its
        // decoy vault. Another vault: z's slot is given this vault's roster,
        // so only the vault key tells the two apart.
        let mine = try snap(a)
        let known = try await addDeviceRun(host: m, typed: other, survivor: p, newPhone: a)
        var forged = theirs.real
        forged.roster[1] = m.pin
        forged.roster[2] = p.pin
        try z.store.save(forged)
        let forgedSnap = try snap(z)
        let different = try await addDeviceRun(host: m, typed: typed, survivor: p, newPhone: z)
        check(try known.newError as? VaultNameError == .alreadySetUp && known.assigned && known.hostWorking && known.id == nil
              && known.refusal == different.refusal && known.hostSaw == different.hostSaw
              && unchanged(a, mine) && z.load(typed)!.share.toBytes() == forgedSnap.real.share.toBytes()
              && z.load(typed)!.roster == forged.roster && (epochs(all) == [e + 3, e + 3, e + 3] && pending(m) == nil),
              "with a host in the stored roster, the decoy vault and a different vault of that name stop at the same step with the same \"Already set up\", and the host sees the same; nothing is saved")
        try put(z, theirs)

        // A host offering a key change that is not later than the one held
        // (the other two as they were before the rejoin): refused, unchanged.
        let s3 = try all.map(snap)
        try put(m, sBehind[0]); try put(p, sBehind[1])
        let old = try await addDeviceRun(host: m, typed: typed, survivor: p, newPhone: a)
        check(try old.newError as? VaultNameError == .alreadySetUp && old.assigned && old.id == nil && unchanged(a, s3[2])
              && epochs(all) == [e + 2, e + 2, e + 3],
              "a rejoin whose new share would not be of a later key change than the one held is refused, the slot unchanged")
        try put(m, s3[0]); try put(p, s3[1])

        // Add device that the other device never confirms (its slots are
        // read-only): the host and the new device hold the next key, the
        // host keeps its previous share for that device. The host's vault
        // was open before the run (the app locks first; the slot does not
        // depend on that): a login it saves later brings nothing back.
        let open = try await unlock(host: m, guest: p, vault: typed)
        _ = await settled(open)
        open.guest.lock()
        let n = Device("Kc New")
        let pSlots = p.dir.appendingPathComponent("slots").path
        let silent = try await addDeviceRun(host: m, typed: typed, survivor: p, newPhone: n, afterPeek: {
            try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: pSlots)
        })
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: pSlots)
        if !n.store.hasVault { try n.store.setVault(try n.load(typed)!.vault) }
        check(silent.hostError as? KeyChangeError == .survivorNotConfirmed(p.name)
              && silent.hostError.map(FailureText.describe) == "\(p.name) did not confirm the key change. Bring it back with Add device"
              && silent.hostOpened == nil && silent.newError == nil && silent.newOpened?.isDecoy == false && silent.survivorError != nil,
              "Add device the other device never confirmed: the host says which device to bring back, in Android's words, and stays locked; the new device, which saved, gets its done and opens the vault")
        check(try silent.id == nil && silent.hostError != nil
              && m.load(typed)!.share.epoch() == e + 4 && n.load(typed)!.share.epoch() == e + 4
              && p.load(typed)!.share.epoch() == e + 3 && pending(m) == [2] && m.load(typed)!.roster[3] == n.pin,
              "Add device the other device never confirmed: the run fails on the host, which holds the new share and roster with the new device, and its previous share for the one that did not confirm")
        try await open.host.save(EntryList.new(site: "after.example", username: "ann", password: "pw-after", notes: ""))
        let kept = try m.load(typed)!
        let afterSave = await open.host.session.contents.entries.map(\.host).sorted()
        open.host.lock(); open.server.stop()
        check(try kept.share.epoch() == e + 4 && kept.roster[3] == n.pin && pending(m) == [2]
              && m.find(other).vault?.share.epoch() == e + 4 && afterSave.contains("after.example")
              && kept.log.toBytes() != s3[0].real.log.toBytes(),
              "a login saved by what was the host's open vault is kept, and does not bring the old share or roster back, or drop the previous share")
        r = try await opens(m, p)
        let r3 = try await opens(p, m)
        check(try r.ok && r.host && !r.guest && r3.ok && r3.guest && pending(m) == [2],
              "the host still unlocks with the device that did not confirm, from its previous share, in both roles")
        r = try await opens(m, n)
        check(r.ok && !r.host && !r.guest, "and with the new device at the new key")

        // That device missed the roster change (device 3 is another now).
        // It rejoins only from a host it still knows: the new device's code
        // is refused before any connection; the old host's brings it back.
        let pBehind = try snap(p)
        let unknownHost = try await addDeviceRun(host: n, typed: typed, survivor: m, newPhone: p)
        check(try unknownHost.newError as? VaultNameError == .alreadySetUp && !unknownHost.assigned && unchanged(p, pBehind),
              "a device that missed a roster change is not brought back by a host it does not know")
        let back = try await addDeviceRun(host: m, typed: typed, survivor: n, newPhone: p)
        check(try back.id == 2 && back.hostError == nil && back.newError == nil
              && p.load(typed)!.roster == m.load(typed)!.roster && p.load(typed)!.roster[3] == n.pin
              && epochs([m, p, n]) == [e + 5, e + 5, e + 5] && pending(m) == nil && pending(p) == nil,
              "the host it knows takes it back under its own id, with the roster as it is now")
        r = try await opens(p, n)
        check(r.ok && !r.host && !r.guest, "and it unlocks with the device it had missed")

        try await waits(m, p, n, e: e + 5)
    }

    /// The waits past a commit end (docs/APP-PROTOCOL.md "Exporting",
    /// "Adding a device"): a host's for `saved`, a guest's for `done`, with
    /// the limits made short. `m`, `p` and `n` are devices 1, 2 and 3 at
    /// epoch `e` with no previous share.
    static func waits(_ m: Device, _ p: Device, _ n: Device, e: UInt32) async throws {
        let all = [m, p, n]
        check(KeyChangeWait.saved == 15 && KeyChangeWait.done == 30 && KeyChangeError.noAnswer.reason == "No answer"
              && FailureText.describe(KeyChangeError.noAnswer) == "No answer",
              "past a commit a host waits 15 s for each saved and a guest 30 s for done, then \"No answer\": Android's limits")
        let wait = 1.0
        KeyChangeWait.saved = wait
        defer { KeyChangeWait.saved = 15 }
        let form = EmergencyForm.qr(passphrase: EmergencyTest.pass)
        /// `d`'s next save of a share later than `epoch` takes `seconds`, once.
        func slow(_ d: Device, after epoch: UInt32, _ seconds: Double, when: @escaping @Sendable (StoredVault) -> Bool = { _ in true }) {
            let done = Box<Bool>()
            d.store.beforeSave = { v in
                guard done.value != true, !v.isDecoy, v.share.epoch() > epoch, when(v) else { return }
                done.value = true
                Thread.sleep(forTimeInterval: seconds)
            }
        }
        func failed(_ r: Result<EmergencyMade?, Error>) -> Error? {
            if case .failure(let e) = r { return e }
            return nil
        }
        func key(_ r: Result<EmergencyMade?, Error>) -> EmergencyMade? { (try? r.get()) ?? nil }

        // An export with a guest whose connection stays open and silent
        // (its save takes longer than the host waits): the host stops
        // waiting, and it is a device that did not confirm.
        slow(n, after: e, wait + 1.5)
        let late = try await exportRun(host: m, typed: typed, guests: [p, n], form: form)
        n.store.beforeSave = nil
        check(late.made?.notConfirmed == n.name && late.made?.notConfirmedSeveral == false && late.hostTook < wait + 1.2
              && late.hostTook >= wait && late.made?.opened != nil && late.text != nil && key(late.guests[0])?.opened != nil
              && key(late.guests[0]).map({ if case .qr(let t) = $0.key { return t == late.text }; return false }) == true
              && failed(late.guests[1]) != nil,
              "an export with a guest that stays silent on an open connection: the host stops waiting after its limit (\(late.hostTook) s) and names it; the host and the guest that saved have the key and open the vault")
        check(try epochs(all) == [e + 1, e + 1, e + 1] && pending(m) == [3] && pending(p) == [1, 3] && pending(n) == [1, 2],
              "it saved after all, too late to be heard: each keeps its previous share for those it has no word from")
        var r = try await opens(m, n)
        let r2 = try await opens(p, n)
        let r3 = try await opens(m, p)
        check(try r.ok && r2.ok && r3.ok && !r.host && !r.guest && all.allSatisfy { try pending($0) == nil },
              "unlocks at the new key confirm every device, and no previous share is left")

        // A host that does not answer after the guests saved (its own save
        // of the first confirmation takes longer than they wait): each guest
        // stops waiting for done, with "No answer", locked, its previous share kept.
        slow(m, after: e + 1, 2 * wait + 1.2, when: { $0.prev.kept?.pending.count == 1 })
        let mute = try await exportRun(host: m, typed: typed, guests: [p, n], form: form)
        m.store.beforeSave = nil
        check(mute.guests.allSatisfy { failed($0) as? KeyChangeError == .noAnswer } && mute.guests.count == 2
              && failed(mute.guests[0]).map(FailureText.describe) == "No answer",
              "an export whose host does not send done: each guest that saved stops waiting after its limit, with \"No answer\", and stays locked")
        check(try epochs(all) == [e + 2, e + 2, e + 2] && pending(p) == [1, 3] && pending(n) == [1, 2]
              && mute.made != nil && mute.made?.notConfirmed == nil && pending(m) == nil,
              "nothing saved is undone: all three hold the new key; each guest keeps its previous share (no done came), the host, which heard both, none")
        r = try await opens(p, n)
        let r4 = try await opens(m, p)
        let r5 = try await opens(m, n)
        check(try r.ok && r4.ok && r5.ok && all.allSatisfy { try pending($0) == nil }, "(unlocks clear the previous shares again)")

        // Neither guest confirms (neither can save): the host names both,
        // in id order whatever the scan order, and "them".
        let s0 = try all.map(snap)
        for d in [p, n] { d.store.beforeSave = { _ in throw CocoaError(.fileWriteNoPermission) } }
        let none = try await exportRun(host: m, typed: typed, guests: [n, p], form: form)
        for d in [p, n] { d.store.beforeSave = nil }
        check(none.made?.notConfirmed == "\(p.name) and \(n.name)" && none.made?.notConfirmedSeveral == true
              && none.made?.notConfirmedLine == "\(p.name) and \(n.name) did not confirm the new code. Bring them back with Add device"
              && none.made?.opened == nil && none.guests.allSatisfy { failed($0) != nil },
              "an export neither guest confirmed: the host still has the key and names both devices, \"Bring them back\"; it stays locked")
        check(EmergencyMade.notConfirmedLine("Pixel and iPhone", picture: true, several: true)
                  == "Pixel and iPhone did not confirm the new key. Bring them back with Add device"
              && EmergencyMade.notConfirmedLine("Pixel", picture: false) == "Pixel did not confirm the new code. Bring it back with Add device"
              && EmergencyMade.namedTogether(["a", "b"]) == "a and b" && EmergencyMade.namedTogether(["a"]) == "a",
              "wording: two devices are \"them\", one is \"it\", for a key and for a code, as on Android")
        check(try epochs(all) == [e + 3, e + 2, e + 2] && pending(m) == [2, 3] && pending(p) == nil && pending(n) == nil,
              "the host holds the new key and its previous share for both; the guests are as they were")
        r = try await opens(m, p)
        check(r.ok && r.host, "and it still unlocks with one of them by its previous share")
        for (d, s) in zip(all, s0) { try put(d, s) }
        // The session just locked may still be writing (its decoy follows
        // each change in a task of its own, `UnlockedDevice.keepDecoy`, which
        // locking does not wait for): on a busy Mac that save landed after
        // the snapshots were put back and the next run began a key change
        // behind. Put back until it has stayed so for two looks.
        var quiet = 0
        for _ in 0..<40 where quiet < 2 {
            try await Task.sleep(nanoseconds: 150_000_000)
            if try epochs(all) == [e + 2, e + 2, e + 2] && pending(m) == nil { quiet += 1; continue }
            quiet = 0
            for (d, s) in zip(all, s0) { try put(d, s) }
        }

        // Add device with the other device silent on an open connection:
        // the host stops waiting, the new device gets its done and opens.
        let q = Device("Kc Fourth")
        let stalled = try await addDeviceRun(host: m, typed: typed, survivor: p, newPhone: q, afterPeek: {
            slow(p, after: e + 2, wait + 1.5)
        })
        p.store.beforeSave = nil
        if !q.store.hasVault { try q.store.setVault(try q.load(typed)!.vault) }
        check(stalled.hostError as? KeyChangeError == .survivorNotConfirmed(p.name) && stalled.hostTook < wait + 1.5 && stalled.hostTook >= wait
              && stalled.hostOpened == nil && stalled.newError == nil && stalled.newOpened?.isDecoy == false
              && stalled.newOpened?.entries.isEmpty == false && stalled.survivorError != nil,
              "Add device with the other device silent on an open connection: the host stops waiting after its limit (\(stalled.hostTook) s) and says which device to bring back; the new device opens the vault with its logins")
        check(try epochs([m, p, q]) == [e + 3, e + 3, e + 3] && pending(m) == [2] && pending(p) == nil && pending(q) == nil
              && m.load(typed)!.roster[3] == q.pin,
              "the host keeps its previous share for that device, which saved after all, too late to be heard")
        r = try await opens(m, p)
        check(try r.ok && !r.host && !r.guest && pending(m) == nil, "an unlock with it at the new key confirms it")

        // Add device whose host does not send done (its save of the other
        // device's confirmation takes longer than the guests wait): the
        // other device and the device coming back stop waiting, "No
        // answer", locked; all three have saved. The new device is one that
        // holds the vault (a rejoin): `n`, replaced above.
        let stuck = try await addDeviceRun(host: m, typed: typed, survivor: p, newPhone: n, afterPeek: {
            slow(m, after: e + 3, 2 * wait + 1.2, when: { $0.prev.kept == nil })
        })
        m.store.beforeSave = nil
        check(stuck.survivorError as? KeyChangeError == .noAnswer && stuck.newError as? KeyChangeError == .noAnswer
              && stuck.survivorOpened == nil && stuck.newOpened == nil,
              "Add device whose host does not send done: the other device and the new one stop waiting after their limit, with \"No answer\", and stay locked")
        check(try stuck.id == 3 && stuck.hostError == nil && epochs(all) == [e + 4, e + 4, e + 4]
              && all.allSatisfy { try pending($0) == nil } && n.load(typed)!.roster == m.load(typed)!.roster
              && m.load(typed)!.roster[3] == n.pin,
              "nothing saved is undone: all three hold the new key and roster, and the host, which heard the other device, keeps no previous share")
        r = try await opens(p, n)
        let r6 = try await opens(m, n)
        check(r.ok && r6.ok && !r.host && !r.guest, "and they unlock with each other")

        // A device that holds the vault never rejoins from a host adding
        // with the emergency key. `p` is replaced (a new device takes its
        // id), so the host no longer knows it and takes its scan; `p` still
        // knows the host, and would come back as device 2 over the new one.
        let x = Device("Kc Fifth")
        let swap = try await addDeviceRun(host: m, typed: typed, survivor: n, newPhone: x)
        if !x.store.hasVault { try x.store.setVault(try x.load(typed)!.vault) }
        let text = try await EmergencyTest.export(host: m, typed: typed, guests: [n, x])
        let withKey = try EmergencyTest.recover(m, text, typed: typed)
        let pWas = try snap(p), hostWas = try snap(m)
        let keyRefused = await thrown { _ = try await EmergencyTest.addWithKeyShown(m, withKey, p, holding: true) }
        let pNow = try snap(p), hostNow = try snap(m)
        check(try swap.id == 2 && swap.hostError == nil && keyRefused as? ProtocolError == .remote("Already set up")
              && pNow.real.share.toBytes() == pWas.real.share.toBytes() && pNow.real.roster == pWas.real.roster
              && pNow.decoy?.share.toBytes() == pWas.decoy?.share.toBytes()
              && hostNow.real.share.toBytes() == hostWas.real.share.toBytes() && hostNow.real.roster[2] == x.pin
              && epochs([m, n, x]) == [e + 6, e + 6, e + 6],
              "a device that holds the vault does not rejoin from a host adding with the emergency key: \"Already set up\" at step 7, as on Android, and nothing saved on either")
    }
}
