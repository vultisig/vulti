// Scan ID and the photos kept with a card or an ID (docs/APP-UI.md "Cards,
// IDs, Wi-Fi, notes and SSH keys"; Shared/Core/ItemScan.swift): what was
// read into the ID form's fields, Vision on a still picture (a licence's
// PDF417, a passport's machine-readable lines), and the photo entries saved
// with the item, kept through an edit and deleted with it.
import CoreImage
import CoreText
import Foundation
import ImageIO
import UniformTypeIdentifiers

enum IdScanTest {
    // ICAO 9303's specimen passport, and a sample California licence's barcode text.
    static let mrz = ["P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<", "L898902C36UTO7408122F1204159ZE184226B<<<<<10"]
    static let aamva = "@\n\u{1e}\rANSI 636014090102DL00410288ZC03290024DLDAQD1234562\nDCSSAMPLE\nDDEN\nDACJOHN\nDDFN\nDADNONE\n"
        + "DBD08312019\nDBB08311977\nDBA08312026\nDAJCA\nDCGUSA\nDDB08292017\r"
    static let licence = ["document": "Driver's licence", "name": "John Sample", "number": "D1234562", "issuer": "CA, USA",
                          "birth": "1977-08-31", "issued": "2019-08-31", "expires": "2026-08-31"]
    static let passport = ["document": "Passport", "name": "Anna Maria Eriksson", "number": "L898902C3", "issuer": "UTO",
                           "birth": "1974-08-12", "expires": "2012-04-15"]

    /// No devices, no network.
    static func run() {
        dates()
        check(IdScan.read(ScanReader.Read(lines: [], barcode: aamva)) == licence, "id scan: a licence's barcode fills the ID's fields")
        check(IdScan.read(ScanReader.Read(lines: ["PASSPORT", "Surname", "ERIKSSON"] + mrz, barcode: nil)) == passport,
              "id scan: a passport's machine-readable lines, among its other text")
        check(IdScan.read(ScanReader.Read(lines: mrz, barcode: "https://example.com")) == passport,
              "id scan: another barcode, then the lines")
        let badCheck = [mrz[0], "L898902C46UTO7408122F1204159ZE184226B<<<<<10"]
        check(IdScan.read(ScanReader.Read(lines: badCheck, barcode: nil)) == nil
              && IdScan.read(ScanReader.Read(lines: ["4111 1111 1111 1111", "JANE SMITH"], barcode: nil)) == nil,
              "id scan: a wrong check digit, or no ID, reads nothing")

        // Vision on still pictures, as a photo or a chosen file is read.
        let code = ScanReader.read(pdf417(aamva), barcodes: true)
        check(code.barcode.flatMap { IdScan.read(ScanReader.Read(lines: [], barcode: $0)) } == licence,
              "id scan: Vision finds the PDF417 on a picture of a licence's back")
        check(ScanReader.read(pdf417(aamva), barcodes: false).barcode == nil, "id scan: a card's scan looks for no barcode")
        let page = ScanReader.read(text(["PASSPORT"] + mrz), barcodes: true)
        check(IdScan.read(page)?["number"] == "L898902C3", "id scan: Vision reads a passport page's machine-readable lines")

        // The photos field, beside the kind's fields.
        let id = Items.new(kind: "identity", title: "", fields: passport, notes: "")
        let with = ScanPhotos.with(id, photos: ["p1", "p2"])
        check(ScanPhotos.ids(with) == ["p1", "p2"] && with.item?.fields[ScanPhotos.field] == "p1,p2",
              "photos: the item lists its photo entries, oldest first")
        let edited = Items.edited(with, title: "Mine", fields: passport.merging(["number": "X1"]) { $1 }, notes: "renew")
        check(ScanPhotos.ids(edited) == ["p1", "p2"] && edited.item?.fields["number"] == "X1",
              "photos: an edit of the kind's fields keeps them")
        check(ScanPhotos.ids(ScanPhotos.with(with, photos: [])) == [] && ScanPhotos.with(with, photos: []).item?.fields[ScanPhotos.field] == nil,
              "photos: none, and the field goes")
        check(!Items.kind("identity")!.fields.contains { $0.key == ScanPhotos.field }, "photos: not one of the form's fields")
        check(ScanPhotos.label(edited.item!) == "Anna Passport UTO photo" && ScanPhotos.kept("card") && ScanPhotos.kept("identity")
              && !ScanPhotos.kept("wifi"), "photos: an ID's own name, \"Anna Passport UTO photo\", whatever its title; for cards and IDs only")
        print("id scan: ok")
    }

    /// Saved with the item on one device, kept through an edit, removed on
    /// the form, deleted with the item; the other device sees the same.
    static func devices() async throws {
        print("-- scanned photos")
        let it = try await unlock(host: mac, guest: phone)
        check(await settled(it), "Mac and phone link")
        let front = try Photos.clean(text(["FRONT"])), back = try Photos.clean(text(["BACK"]))
        let new = Items.new(kind: "identity", title: "", fields: passport, notes: "")
        let saved = try await it.host.saveItem(new, photos: [front, back], removing: [])
        var all = await it.host.session.contents.entries
        let photos = ScanPhotos.entries(of: saved, in: all)
        check(photos.count == 2 && ScanPhotos.ids(saved) == photos.map(\.id),
              "a scanned ID's two photos are saved as file entries it lists")
        check(photos.allSatisfy { $0.file?.label == "Anna Passport UTO photo" && $0.file?.folder == ScanPhotos.folder && $0.file?.mime == Photos.mime },
              "each labelled with the ID's name, \"Anna Passport UTO photo\", in the folder Scans")
        check(try await it.host.fileData(photos[0]) == front, "the photo opens as it was saved")
        check(await settled(it), "they sync")
        let phoneAll = await it.guest.session.contents.entries
        let onPhone = phoneAll.first { $0.id == saved.id }
        check(onPhone.map { ScanPhotos.entries(of: $0, in: phoneAll).count } == 2, "the phone has the item and its photos")

        // Edit on the phone: a field changed, the back removed, a new one taken.
        let again = try Photos.clean(text(["AGAIN"]))
        let edited = Items.edited(onPhone!, title: "Travel", fields: passport.merging(["number": "X1"]) { $1 }, notes: "")
        let kept = [photos[0].id]
        try await it.guest.saveItem(ScanPhotos.with(edited, photos: kept), photos: [again], removing: [photos[1].id])
        check(await settled(it), "the edit syncs")
        all = await it.host.session.contents.entries
        let now = all.first { $0.id == saved.id }!
        let nowPhotos = ScanPhotos.entries(of: now, in: all)
        check(now.item?.fields["number"] == "X1" && nowPhotos.count == 2 && nowPhotos[0].id == photos[0].id
              && nowPhotos[1].file?.label == "Anna Passport UTO photo", "the kept photo stays, the new one follows it")
        check(!all.contains { $0.id == photos[1].id && !$0.deleted }, "the photo removed on the form is deleted")

        // An id whose entry is gone is skipped.
        let ghost = ScanPhotos.with(now, photos: ScanPhotos.ids(now) + ["gone"])
        check(ScanPhotos.entries(of: ghost, in: all).count == 2, "a photo whose entry is gone is skipped")

        // Delete: the item and its photos, everywhere.
        try await it.host.deleteItem(now)
        check(await settled(it), "the delete syncs")
        let ids = Set([saved.id] + ScanPhotos.ids(now))
        for d in [it.host, it.guest] {
            let left = await d.session.contents.entries.filter { ids.contains($0.id) && !$0.deleted }
            check(left.isEmpty, "the item and its photos are deleted")
        }
        it.lock()
    }

    /// A PNG of `message` as a PDF417 barcode, on white with a margin.
    static func pdf417(_ message: String) -> Data {
        let f = CIFilter(name: "CIPDF417BarcodeGenerator")!
        f.setValue(Data(message.utf8), forKey: "inputMessage")
        let code = f.outputImage!.samplingNearest().transformed(by: CGAffineTransform(scaleX: 4, y: 4))
        let canvas = code.extent.insetBy(dx: -60, dy: -60)
        let image = code.transformed(by: .identity).composited(over: CIImage(color: .white).cropped(to: canvas))
        return png(CIContext().createCGImage(image, from: canvas)!)
    }

    /// A PNG of these lines in a monospaced face, black on white.
    static func text(_ lines: [String]) -> Data {
        let w = 1800, lh = 70, h = lh * (lines.count + 2)
        let ctx = CGContext(data: nil, width: w, height: h, bitsPerComponent: 8, bytesPerRow: 0,
                            space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        ctx.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 1))
        ctx.fill(CGRect(x: 0, y: 0, width: w, height: h))
        let font = CTFontCreateWithName("Courier" as CFString, 34, nil)
        for (i, line) in lines.enumerated() {
            let s = NSAttributedString(string: line, attributes: [NSAttributedString.Key(kCTFontAttributeName as String): font,
                                                                  NSAttributedString.Key(kCTForegroundColorAttributeName as String):
                                                                      CGColor(red: 0, green: 0, blue: 0, alpha: 1)])
            ctx.textPosition = CGPoint(x: 40, y: h - lh * (i + 1) - 20)
            CTLineDraw(CTLineCreateWithAttributedString(s), ctx)
        }
        return png(ctx.makeImage()!)
    }

    private static func png(_ image: CGImage) -> Data {
        let out = NSMutableData()
        let dest = CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(dest, image, nil)
        CGImageDestinationFinalize(dest)
        return out as Data
    }

    /// A date field's value (ItemDates in Shared/Core/Items.swift): parsed, written and shown.
    static func dates() {
        var utc = Calendar(identifier: .gregorian)
        utc.timeZone = TimeZone(identifier: "UTC")!
        var sydney = Calendar(identifier: .gregorian)
        sydney.timeZone = TimeZone(identifier: "Australia/Sydney")!
        let d = ItemDates.date("2031-07-08", calendar: utc)
        check(d.map { utc.dateComponents([.year, .month, .day], from: $0) } == DateComponents(year: 2031, month: 7, day: 8),
              "item dates: YYYY-MM-DD is that day")
        check(d.map { ItemDates.text($0, calendar: utc) } == "2031-07-08"
              && ItemDates.date("2031-07-08", calendar: sydney).map { ItemDates.text($0, calendar: sydney) } == "2031-07-08",
              "item dates: the day written back as it was, in any time zone")
        check(["", "2031-7-8", "08/07/2031", "2031-02-30", "2031-13-01", "2031-07-08 ", "２０３１-07-08", "abcd-ef-gh", "2031-07"]
              .allSatisfy { ItemDates.date($0, calendar: utc) == nil }, "item dates: anything else is not a date")
        check(ItemDates.text(Date(timeIntervalSince1970: 0), calendar: utc) == "1970-01-01", "item dates: a day as YYYY-MM-DD")
        let gb = ItemDates.readable("2031-07-08", locale: Locale(identifier: "en_GB"), calendar: utc)
        check(gb == "8 Jul 2031", "item dates: shown as read (\(gb))")
        check(ItemDates.readable("2031-07-08", locale: Locale(identifier: "en_US"), calendar: utc) == "Jul 8, 2031",
              "item dates: in the reader's own order")
        check(ItemDates.readable("31/08/2019", locale: Locale(identifier: "en_GB"), calendar: utc) == "31/08/2019",
              "item dates: text that is not a date shown as it is")
        check(Items.kind("identity")?.fields.filter(\.date).map(\.key) == ["birth", "issued", "expires"],
              "item dates: the ID's date fields")
        print("item dates: ok")
    }
}
