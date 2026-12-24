// Password history across two devices, and photos: metadata stripped
// before sealing (docs/APP-UI.md "Photos", SPEC.md 6.15). A photo with GPS
// and camera EXIF is made here and fed through `Photos.clean`, the code path
// the camera and the photo picker use.
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

enum HistoryPhotoTest {
    static func run() async throws {
        try await history()
        try await photos()
    }

    static func history() async throws {
        print("-- password history")
        let h = try await unlock(host: mac, guest: phone)
        check(await settled(h), "Mac and phone link")
        try await h.host.save(EntryList.new(site: "history.example", username: "hal", password: "first-pw"))
        check(await settled(h), "a new login syncs")
        func on(_ d: UnlockedDevice) async -> Entry? {
            await d.session.contents.entries.first { $0.host == "history.example" }
        }
        let fresh = await on(h.guest)!
        check(fresh.passwordHistory.isEmpty, "a new login has no password history")

        // The phone changes the password; the Mac sees the old one in the history.
        let before = VaultOps.now()
        try await h.guest.save(EntryList.edited(fresh, site: fresh.host, username: fresh.username, password: "second-pw",
                                                notes: fresh.notes, quick: fresh.quick))
        check(await settled(h), "the change syncs")
        let m1 = await on(h.host)!
        check(m1.password == "second-pw" && m1.passwordHistory.map(\.password) == ["first-pw"]
              && m1.passwordHistory[0].replacedAt >= before,
              "the Mac has the new password and the replaced one, dated, under Password history")

        // A notes-only edit adds nothing; a second change on the Mac reaches the phone.
        try await h.host.save(EntryList.edited(m1, site: m1.host, username: m1.username, password: m1.password,
                                               notes: "notes only", quick: m1.quick))
        check(await settled(h), "a notes-only edit syncs")
        let m2 = await on(h.host)!
        check(m2.passwordHistory == m1.passwordHistory, "an edit that keeps the password adds no history")
        try await h.host.save(EntryList.edited(m2, site: m2.host, username: m2.username, password: "third-pw",
                                               notes: m2.notes, quick: m2.quick))
        check(await settled(h), "a second change syncs")
        let p3 = await on(h.guest)!
        check(p3.password == "third-pw" && p3.passwordHistory.map(\.password) == ["second-pw", "first-pw"],
              "the phone has both earlier passwords, newest first")

        // History stays with the vault: not in what members get, not in the quick store.
        let contents = await h.host.session.contents
        let all = SharedState(all: true, ids: [], members: [], createdAt: 0, updatedAt: 0)
        let shared = sharedLogins(state: all, entries: contents.entries)
        check(shared.contains { $0.id == p3.id } && shared.allSatisfy { $0.passwordHistory.isEmpty },
              "the logins members get carry no password history")
        check(sharedDigest(state: all, entries: contents.entries) == sharedDigest(
                  state: all, entries: contents.entries.map { var e = $0; e.passwordHistory = []; return e }),
              "and the history does not change what members are sent")

        // Delete on the phone: gone on both, and the marker keeps no history.
        try await h.guest.delete(p3)
        check(await settled(h), "the delete syncs")
        let goneMac = await on(h.host), gonePhone = await on(h.guest)
        check(goneMac == nil && gonePhone == nil, "the login and its history are gone on both devices")
        h.lock()
    }

    /// A JPEG with a location, a capture time, a camera and a comment, and
    /// an orientation tag, like a phone photo.
    static func phonePhoto(width: Int, height: Int, orientation: Int = 1, type: UTType = .jpeg) -> Data? {
        guard let ctx = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        ctx.setFillColor(CGColor(red: 0.9, green: 0.1, blue: 0.1, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: width / 2, height: height))
        ctx.setFillColor(CGColor(red: 0.1, green: 0.2, blue: 0.9, alpha: 1))
        ctx.fill(CGRect(x: width / 2, y: 0, width: width - width / 2, height: height))
        guard let image = ctx.makeImage() else { return nil }
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, type.identifier as CFString, 1, nil) else { return nil }
        let props: [CFString: Any] = [
            kCGImagePropertyOrientation: orientation,
            kCGImagePropertyGPSDictionary: [
                kCGImagePropertyGPSLatitude: 51.500729, kCGImagePropertyGPSLatitudeRef: "N",
                kCGImagePropertyGPSLongitude: 0.124625, kCGImagePropertyGPSLongitudeRef: "W",
                kCGImagePropertyGPSAltitude: 12.5,
            ],
            kCGImagePropertyExifDictionary: [
                kCGImagePropertyExifDateTimeOriginal: "2026:11:28 14:03:12",
                kCGImagePropertyExifLensModel: "HarnessLens 26mm",
                kCGImagePropertyExifUserComment: "HarnessSecretComment",
            ],
            kCGImagePropertyTIFFDictionary: [
                kCGImagePropertyTIFFMake: "HarnessMake", kCGImagePropertyTIFFModel: "HarnessModel 15",
            ],
            kCGImagePropertyIPTCDictionary: [kCGImagePropertyIPTCCity: "HarnessCity"],
            kCGImageDestinationLossyCompressionQuality: 0.9,
        ]
        CGImageDestinationAddImage(dest, image, props as CFDictionary)
        return CGImageDestinationFinalize(dest) ? out as Data : nil
    }

    /// Nothing in `data` says where, when or with what it was taken.
    static func identifying(_ data: Data) -> [String] {
        var found: [String] = []
        let p = Photos.properties(data)
        if p[kCGImagePropertyGPSDictionary] != nil { found.append("GPS") }
        if let t = p[kCGImagePropertyTIFFDictionary] as? [CFString: Any], t[kCGImagePropertyTIFFMake] != nil || t[kCGImagePropertyTIFFModel] != nil {
            found.append("camera")
        }
        if let x = p[kCGImagePropertyExifDictionary] as? [CFString: Any],
           x[kCGImagePropertyExifDateTimeOriginal] != nil || x[kCGImagePropertyExifLensModel] != nil || x[kCGImagePropertyExifUserComment] != nil {
            found.append("EXIF")
        }
        if p[kCGImagePropertyIPTCDictionary] != nil { found.append("IPTC") }
        if let o = p[kCGImagePropertyOrientation] as? Int, o != 1 { found.append("orientation") }
        for marker in ["Exif\0\0", "HarnessMake", "HarnessModel", "HarnessLens", "HarnessSecretComment", "HarnessCity",
                       "2026:11:28", "http://ns.adobe.com/xap"] where data.range(of: Data(marker.utf8)) != nil {
            found.append("bytes: \(marker.replacingOccurrences(of: "\0", with: ""))")
        }
        return found
    }

    static func size(_ data: Data) -> (Int, Int) {
        let p = Photos.properties(data)
        return (p[kCGImagePropertyPixelWidth] as? Int ?? 0, p[kCGImagePropertyPixelHeight] as? Int ?? 0)
    }

    static func photos() async throws {
        print("-- photos: metadata stripped before sealing")
        let original = phonePhoto(width: 600, height: 400, orientation: 6)!
        check(identifying(original).contains("GPS") && identifying(original).contains("camera"),
              "the test photo carries a location and a camera: \(identifying(original))")
        let clean = try Photos.clean(original)
        check(identifying(clean).isEmpty, "after Photos.clean nothing identifying is left: \(identifying(clean))")
        check(Photos.properties(clean)[kCGImagePropertyGPSDictionary] == nil, "no GPS dictionary")
        check(size(clean) == (400, 600), "the orientation is applied to the pixels (600x400 turned to \(size(clean)))")
        check(clean.prefix(3) == Data([0xFF, 0xD8, 0xFF]), "it is a JPEG")

        // HEIC, as the iPhone camera and photo library give it, where this Mac can write one.
        if let heic = phonePhoto(width: 640, height: 480, type: .heic) {
            let c = try Photos.clean(heic)
            check(identifying(heic).contains("GPS") && identifying(c).isEmpty && size(c) == (640, 480)
                  && c.prefix(2) == Data([0xFF, 0xD8]),
                  "a HEIC photo with a location becomes a JPEG without it")
        }

        // Very large photos are scaled down; ordinary ones keep their size.
        let big = phonePhoto(width: 6000, height: 3000)!
        let bigClean = try Photos.clean(big)
        check(size(bigClean) == (Photos.maxPixels, Photos.maxPixels / 2) && identifying(bigClean).isEmpty,
              "a 6000x3000 photo is scaled to \(size(bigClean)) (longest side \(Photos.maxPixels))")
        check(size(try Photos.clean(phonePhoto(width: 4032, height: 3024)!)) == (4032, 3024),
              "a 12 MP photo keeps its size")
        check((try? Photos.clean(Data("not a photo".utf8))) == nil, "something that is not an image is refused")
        check(Photos.name(at: Date(timeIntervalSince1970: 0), index: 0).hasPrefix("Photo ")
              && Photos.name(at: Date(timeIntervalSince1970: 0), index: 2).hasSuffix("-3.jpg"),
              "photos are named \"Photo <date time>.jpg\", later ones of one pick \"-2\", \"-3\"")

        // Through the vault: the blob holds the cleaned photo, the other device opens it.
        let h = try await unlock(host: mac, guest: phone)
        check(await settled(h), "Mac and phone link")
        let added = try await h.host.addFile(clean, name: Photos.name(), mime: Photos.mime, label: "", notes: "")
        check(added.file.map(Photos.isImage) == true && added.file?.mime == "image/jpeg", "a photo is an image file entry")
        check(mac.store.blobs.read(added.file!.blob).map { $0.range(of: Data([0xFF, 0xD8, 0xFF])) == nil } == true,
              "its blob is encrypted")
        check(await settled(h), "the photo's entry syncs")
        check(await eventually { phone.store.blobs.has(added.file!.blob) }, "and its blob reaches the phone")
        let onPhone = await h.guest.session.contents.entries.first { $0.id == added.id }
        let opened = try await h.guest.fileData(onPhone!)
        check(opened == clean && identifying(opened).isEmpty, "the phone opens the same photo, still without metadata")
        try await h.host.delete(added)
        check(await settled(h), "deleting the photo syncs")
        h.lock()
    }
}
