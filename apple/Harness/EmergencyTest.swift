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
        check(isEmergencyKey(text: key1) && key1.count == 268, "the export gives a \(key1.count)-character key")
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
        try m.store.save(lostMac)
        try a.store.save(lostAndroid)
        check(await thrown { _ = try await unlock(host: p, guest: a, vault: "family vault") } != nil,
              "the lost devices can no longer unlock")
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
            // Choose another picture on the maker: picture 2 replaces the first everywhere.
            guard let png2 = try makePicture(on: lb, gallery: 2) else { throw ProtocolError.unexpected("no second picture") }
            let got2 = PictureKeyLink.Event.picture(by: b.name, n: 2)
            let replaced = await eventually { ea.seen == [made, got1, got2] && ec.seen == [made, got1, got2] }
            check(replaced && png2 != png && host.received?.png == png2 && lc.received?.png == png2 && lc.received?.n == 2,
                  "the guest that made it keeps the key: Choose another picture sends picture 2, which replaces the first on the others")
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

    static func addWithKeyShown(_ d: Device, _ r: (stored: StoredVault, unlocked: UnlockedVault, key: KeyShare, hosts: [String]),
                                _ newDevice: Device) async throws -> (id: UInt8, hostKey: KeyShare?, guestKey: KeyShare?) {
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
            guard f.vault == nil else { throw VaultNameError.alreadySetUp }
            var hooks = AddDeviceGuest.NewPhoneHooks()
            hooks.key = { shown.resolve($0) }
            let opened = Box<Reopened>()
            hooks.opened = { opened.value = $0 }
            let v = try await AddDeviceGuest.join(qr: s.qr, name: s.vaultName, slot: f.slot, decoySlot: f.decoySlot,
                                                  store: newDevice.store, identity: newDevice.identity, locator: loc,
                                                  hooks: hooks)
            try newDevice.store.setMain(v.vault)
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
