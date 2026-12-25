// "Scan card" (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"): the
// parser of the text read off a card's front (Shared/Core/CardScan.swift).
// No camera, no network.
import CoreGraphics
import Foundation
import ImageIO

enum CardScanTest {
    static func run() {
        let front = CardScan.read(["MY BANK", "DEBIT", "4111 1111 1111 1111", "VALID", "THRU", "04/27", "JANE Q SMITH", "VISA"])
        check(front == CardScan.Found(cardholder: "JANE Q SMITH", number: "4111111111111111", expiry: "04/27"),
              "card scan: name, number and expiry from a card's front (\(front))")
        check(front.fields == ["cardholder": "JANE Q SMITH", "number": "4111111111111111", "expiry": "04/27"],
              "card scan: the card kind's field keys, and no CVV")

        check(CardScan.read(["4111 1111 1111 1112"]).number == nil, "card scan: a number failing the Luhn check is not a card number")
        check(CardScan.read(["3782 822463 10005"]).number == "378282246310005", "card scan: 15 digits (4-6-5)")
        check(CardScan.read(["5555 5555", "5555 4444"]).number == "5555555555554444", "card scan: a number read in two pieces")
        check(CardScan.read(["4111 1111 1111 1111 12/27"]).number == "4111111111111111", "card scan: the date after the number is not part of it")

        check(CardScan.read(["VALID FROM 01/22", "VALID THRU 09/2029"]).expiry == "09/29", "card scan: MM/YYYY by VALID THRU, as MM/YY")
        check(CardScan.read(["01/22   09/26"]).expiry == "09/26", "card scan: without a label, the later date")
        check(CardScan.read(["13/27", "00/25"]).expiry == nil, "card scan: month 01 to 12 only")

        check(CardScan.read(["MASTERCARD", "VALID THRU", "PLATINUM DEBIT"]).cardholder == nil,
              "card scan: network, label and card-type words are not a name")
        check(CardScan.read(["Jane Smith"]).cardholder == nil && CardScan.read(["JANE"]).cardholder == nil,
              "card scan: the name is two or more words in capitals")
        check(CardScan.read(["CVV 123", "SIGNATURE"]).isEmpty, "card scan: nothing read from a card's back")

        // The core's parser and the Swift there was.
        for lines in [["MY BANK", "4111 1111 1111 1111", "VALID THRU 04/27", "JANE Q SMITH"], ["4111-1111", "1111-1111"], [], ["", "JO. O'BRIEN"],
                      ["1", "2 4111 1111 1111 1111", "01/30"], ["ZOE\u{308} SMITH", "EXP 12-2031"], ["LINE ONE\nJANE SMITH"]] {
            let found = readCardFront(lines: lines), before = CardScanBefore.read(lines)
            check(found.cardholder == before.cardholder && found.expiry == before.expiry && found.number?.count == before.number.map { UInt32($0.count) },
                  "card scan: the core's parser and the Swift one (\(lines.count) lines)")
        }
        check(readCardFront(lines: ["12 34", "4111 1111 1111 1111"]).number == CardNumberPlace(skip: 4, count: 16),
              "card scan: the core says where the number is, not what")
        // Where they differ: a number that is no letter is none, and 𝟜 is no digit.
        check(readCardFront(lines: ["ⅧⅧ ⒶⒷ"]).cardholder == nil && CardScanBefore.read(["ⅧⅧ ⒶⒷ"]).cardholder != nil,
              "card scan: numerals and circled letters are no name")
        print("card scan: ok")
        frame()
    }

    /// The scan camera's frame and the crop to it (ScanFrame in Shared/Core/ItemScan.swift).
    static func frame() {
        let size = CGSize(width: 390, height: 800)
        let card = ScanFrame.rects(in: size, shape: .card)
        check(card.count == 1 && abs(card[0].width - 343.2) < 0.01 && abs(card[0].width / card[0].height - 85.6 / 54) < 0.001
              && abs(card[0].midX - 195) < 0.01 && abs(card[0].midY - 400) < 0.01,
              "scan frame: 88% of the width, ID-1's shape, centred")
        let page = ScanFrame.rects(in: size, shape: .passport)
        check(page.count == 1 && abs(page[0].width - 343.2) < 0.01 && abs(page[0].width / page[0].height - 125.0 / 88) < 0.001
              && abs(page[0].midY - 360) < 0.01, "scan frame: a passport's photo page, 88% of the width, centred at 45%")
        let sides = ScanFrame.rects(in: size, shape: .idCard)
        check(ScanFrame.Shape.idCard.sides == ["Front", "Back"] && sides.count == 2
              && abs(sides[0].midY - 232) < 0.01 && abs(sides[1].midY - 512) < 0.01
              && abs(sides[0].width - 312) < 0.01 && abs(sides[0].width / sides[0].height - 85.6 / 54) < 0.001
              && sides[0].maxY < sides[1].minY && abs(sides[0].midX - 195) < 0.01,
              "scan frame: an ID card's front at 29% above its back at 64%, 80% of the width")
        let short = ScanFrame.rects(in: CGSize(width: 390, height: 400), shape: .idCard)
        check(abs(short[0].height - 120) < 0.01 && abs(short[0].width / short[0].height - 85.6 / 54) < 0.001,
              "scan frame: at most 30% of the height each")

        // Scan ID's two sides: the back's barcode, then the machine-readable lines on either side.
        let mrz = IdScanTest.mrz, aamva = IdScanTest.aamva
        check(IdScan.read(front: ScanReader.Read(lines: mrz), back: ScanReader.Read(lines: [], barcode: aamva)) == IdScanTest.licence,
              "id scan: the back's barcode first")
        check(IdScan.read(front: ScanReader.Read(lines: ["IDENTITY CARD", "ERIKSSON"]), back: ScanReader.Read(lines: mrz))
              == IdScanTest.passport,
              "id scan: the machine-readable lines on the back")
        check(IdScan.read(front: ScanReader.Read(lines: mrz), back: nil) == IdScanTest.passport, "id scan: one side alone")
        check(IdScan.read(front: ScanReader.Read(lines: ["HELLO"]), back: ScanReader.Read(lines: ["WORLD"])) == nil,
              "id scan: nothing read from either side")

        let r = CGRect(x: 0.25, y: 0.2, width: 0.5, height: 0.6)
        check(near(ScanFrame.upright(r, turnedClockwise: 0), r), "scan frame: an unturned photo keeps the rect")
        let up = ScanFrame.upright(r, turnedClockwise: 90)
        check(near(up, CGRect(x: 0.2, y: 0.25, width: 0.6, height: 0.5)), "scan frame: the sensor's rect on an upright phone's photo (\(up))")
        check(near(ScanFrame.upright(r, turnedClockwise: 180), CGRect(x: 0.25, y: 0.2, width: 0.5, height: 0.6))
              && near(ScanFrame.upright(r, turnedClockwise: 270), CGRect(x: 0.2, y: 0.25, width: 0.6, height: 0.5))
              && near(ScanFrame.upright(CGRect(x: 0, y: 0, width: 0.5, height: 0.25), turnedClockwise: 270),
                      CGRect(x: 0, y: 0.5, width: 0.25, height: 0.5)),
              "scan frame: turned half and three quarters")

        check(ScanFrame.crop(CGRect(x: 0.2, y: 0.25, width: 0.6, height: 0.5), width: 3000, height: 4000)
              == CGRect(x: 546, y: 940, width: 1908, height: 2120), "scan frame: the crop in pixels, 3% past the frame each side")
        check(ScanFrame.crop(CGRect(x: -0.1, y: 0.9, width: 0.5, height: 0.5), width: 100, height: 100)
              == CGRect(x: 0, y: 88, width: 42, height: 12), "scan frame: a frame past the photo's edge is cut at it")
        check(ScanFrame.crop(CGRect(x: 2, y: 2, width: 0.5, height: 0.5), width: 100, height: 100) == nil
              && ScanFrame.crop(.zero, width: 100, height: 100) == nil, "scan frame: nothing of the frame in the photo")

        // A sensor-shaped photo (400 x 300) tagged to show turned clockwise, as an
        // upright phone takes it, the frame's part red and the rest blue.
        let sensor = CGRect(x: 0.25, y: 0.2, width: 0.5, height: 0.6)
        guard let photo = jpeg(width: 400, height: 300, red: CGRect(x: 100, y: 60, width: 200, height: 180), orientation: 6),
              let out = ScanFrame.cropped(photo, sensorRect: sensor, turnedClockwise: 90),
              let src = CGImageSourceCreateWithData(out as CFData, nil),
              let img = CGImageSourceCreateImageAtIndex(src, 0, nil) else { check(false, "scan frame: the cropped photo decodes"); return }
        check(abs(img.width - 191) <= 1 && abs(img.height - 212) <= 1, "scan frame: the photo turned upright, then cut to the frame (\(img.width) x \(img.height))")
        let w = img.width, h = img.height
        let inside = [(w / 2, h / 2), (w / 10, h / 10), (w * 9 / 10, h / 10), (w / 10, h * 9 / 10), (w * 9 / 10, h * 9 / 10)]
        check(inside.allSatisfy { isRed(img, $0.0, $0.1) }, "scan frame: what is kept is the frame's part")
        print("scan frame: ok")
    }

    private static func near(_ a: CGRect, _ b: CGRect) -> Bool {
        abs(a.minX - b.minX) < 1e-9 && abs(a.minY - b.minY) < 1e-9 && abs(a.width - b.width) < 1e-9 && abs(a.height - b.height) < 1e-9
    }

    /// `red` in top-down pixels.
    private static func jpeg(width: Int, height: Int, red: CGRect, orientation: Int) -> Data? {
        guard let ctx = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
        else { return nil }
        ctx.setFillColor(red: 0, green: 0, blue: 1, alpha: 1)
        ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
        ctx.setFillColor(red: 1, green: 0, blue: 0, alpha: 1)
        ctx.fill(CGRect(x: red.minX, y: CGFloat(height) - red.maxY, width: red.width, height: red.height))
        guard let image = ctx.makeImage() else { return nil }
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, "public.jpeg" as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, [kCGImagePropertyOrientation: orientation] as CFDictionary)
        return CGImageDestinationFinalize(dest) ? out as Data : nil
    }

    /// The pixel at (x, y), top-down, is mostly red.
    private static func isRed(_ img: CGImage, _ x: Int, _ y: Int) -> Bool {
        var px = [UInt8](repeating: 0, count: 4)
        guard let ctx = CGContext(data: &px, width: 1, height: 1, bitsPerComponent: 8, bytesPerRow: 4,
                                  space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)
        else { return false }
        ctx.draw(img, in: CGRect(x: -x, y: y - img.height + 1, width: img.width, height: img.height))
        return px[0] > 200 && px[2] < 60
    }
}
