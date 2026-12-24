// Scan card and Scan ID (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
// keys"; SPEC.md 6.16 "Scanning and photos"): a still photo, never a live
// feed, read on the device with Vision; an ID's fields from the core
// (`idFromBarcode`, `idFromText`); and the photo kept with the item as
// photo file entries in the folder "Scans", listed in the item's `photos`
// field (`itemPhotos` / `itemWithPhotos`). Nothing here is logged.
import CoreGraphics
import Foundation
import ImageIO
import Vision

/// What Vision finds in one photo.
enum ScanReader {
    struct Read: Equatable {
        /// The lines of text, top to bottom as Vision gives them.
        var lines: [String] = []
        /// The first PDF417 barcode's text (the back of a US or Canadian licence).
        var barcode: String?
    }

    /// The photo's text lines and, with `barcodes`, its PDF417 barcode,
    /// upright as its orientation says. Slow: call it off the main thread.
    static func read(_ data: Data, barcodes: Bool) -> Read {
        guard let src = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary)
        else { return Read() }
        return read(src, barcodes: barcodes)
    }

    static func read(url: URL, barcodes: Bool) -> Read {
        guard let src = CGImageSourceCreateWithURL(url as CFURL, nil) else { return Read() }
        return read(src, barcodes: barcodes)
    }

    private static func read(_ src: CGImageSource, barcodes: Bool) -> Read {
        let opts = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                    kCGImageSourceThumbnailMaxPixelSize: 3000] as CFDictionary
        guard let image = CGImageSourceCreateThumbnailAtIndex(src, 0, opts) else { return Read() }
        let text = VNRecognizeTextRequest()
        text.recognitionLevel = .accurate
        text.usesLanguageCorrection = false
        var requests: [VNRequest] = [text]
        let codes = VNDetectBarcodesRequest()
        if barcodes {
            codes.symbologies = [.pdf417]
            requests.append(codes)
        }
        try? VNImageRequestHandler(cgImage: image).perform(requests)
        let lines = (text.results ?? []).compactMap { $0.topCandidates(1).first?.string }
        let barcode = barcodes ? (codes.results ?? []).lazy.compactMap(\.payloadStringValue).first : nil
        return Read(lines: lines, barcode: barcode)
    }
}

/// Scan ID: the ID form's fields from what was read.
enum IdScan {
    /// The licence's barcode first, else the passport's or ID card's
    /// machine-readable lines. Only the fields found; nil: nothing read.
    static func read(_ r: ScanReader.Read) -> [String: String]? { read(front: r, back: nil) }

    /// An ID card's two sides (Scan ID on iPhone): a barcode, the back's
    /// first (a licence's PDF417); else the machine-readable lines in the
    /// front's text then the back's; else the card's printed text, front
    /// then back (the back may carry the expiry the front's glare hides).
    static func read(front: ScanReader.Read?, back: ScanReader.Read?) -> [String: String]? {
        named(front: front, back: back)?.fields
    }

    /// As `read(front:back:)`, with the name the core gives what was read
    /// ("AJ Passport AUS"), for an empty Name.
    static func named(front: ScanReader.Read?, back: ScanReader.Read?) -> (fields: [String: String], title: String)? {
        func found(_ item: Item?) -> (fields: [String: String], title: String)? {
            guard let item, let f = fields(item) else { return nil }
            return (f, item.title)
        }
        for code in [back?.barcode, front?.barcode].compactMap({ $0 }) {
            if let f = found(idFromBarcode(text: code)) { return f }
        }
        let lines = (front?.lines ?? []) + (back?.lines ?? [])
        if !lines.isEmpty, let f = found(idFromText(lines: lines)) { return f }
        return found(printed(front: front?.lines ?? [], back: back?.lines ?? []))
    }

    /// A card's printed text: a Medicare card, a licence with no barcode read, another card (core `idFromPrintedText`; the name from the front only).
    private static func printed(front: [String], back: [String]) -> Item? {
        front.isEmpty && back.isEmpty ? nil : idFromPrintedText(front: front, back: back)
    }

    private static func fields(_ item: Item) -> [String: String]? {
        guard item.kind == "identity" else { return nil }
        let f = item.fields.filter { $0.key != ScanPhotos.field && !$0.value.isEmpty }
        return f.isEmpty ? nil : f
    }
}

/// The photos kept with a card or an ID.
enum ScanPhotos {
    /// The item field that lists them (core `item::PHOTOS`); not one of the kind's fields.
    static let field = "photos"
    /// The most a form keeps (front and back, and a spare).
    static let limit = 4
    /// The folder their file entries go in.
    static let folder = "Scans"

    /// Only cards and IDs keep their photos.
    static func kept(_ kind: String) -> Bool { kind == "card" || kind == "identity" }

    /// "AJ Driver's licence NT photo": an ID's own name, else the item's (core `photo_label`).
    static func label(_ item: Item) -> String { itemPhotoLabel(item: item) }

    /// The photo entry ids the item lists, oldest first.
    static func ids(_ e: Entry) -> [String] { e.item.map { itemPhotos(item: $0) } ?? [] }

    /// Its photos' entries that are still there (one whose entry is gone is skipped), oldest first.
    static func entries(of e: Entry, in all: [Entry]) -> [Entry] {
        let byId = Dictionary(all.filter { !$0.deleted && $0.file != nil }.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        return ids(e).compactMap { byId[$0] }
    }

    /// The item entry listing exactly `ids` (none: the field goes).
    static func with(_ e: Entry, photos ids: [String]) -> Entry {
        guard let item = e.item else { return e }
        var x = e
        x.item = itemWithPhotos(item: item, ids: ids)
        return x
    }

    /// Delete: the item's deletion marker and its photos'.
    static func deletion(_ e: Entry, in all: [Entry]) -> [Entry] {
        [VaultOps.deletionMarker(e)] + entries(of: e, in: all).map(VaultOps.deletionMarker)
    }
}

extension UnlockedDevice {
    /// Save a card or ID (add or edit) with its photos: each new photo
    /// (`photos`, already cleaned by `Photos.clean`) becomes a photo file
    /// entry in "Scans", saved before the item; the item then lists the
    /// photos it already listed and the new ones, and the entries in
    /// `removing` are deleted with it. Returns the saved item.
    @discardableResult
    func saveItem(_ entry: Entry, photos: [Data], removing: [String], at when: Date = Date()) async throws -> Entry {
        guard let item = entry.item else { throw StorageError(message: "Not an item") }
        var ids = itemPhotos(item: item).filter { !removing.contains($0) }
        let label = ScanPhotos.label(item)
        for (i, data) in photos.enumerated() {
            let file = try await addFile(data, name: Photos.name(at: when, index: i), mime: Photos.mime, label: label, notes: "",
                                         folder: ScanPhotos.folder)
            ids.append(file.id)
        }
        let saved = ScanPhotos.with(entry, photos: ids)
        let all = await session.contents.entries
        let gone = all.filter { removing.contains($0.id) && !$0.deleted && $0.file != nil }.map(VaultOps.deletionMarker)
        try await saveAll([saved] + gone)
        return saved
    }

    /// Delete an item and the photos it lists.
    func deleteItem(_ entry: Entry) async throws {
        try await saveAll(ScanPhotos.deletion(entry, in: await session.contents.entries))
    }
}

/// Scan card and Scan ID on iPhone: the camera's frame in the document's
/// shape, and the photo cropped to it. The geometry only; the camera is
/// `ScanCamera` (Shared/UI/PhotoViews.swift).
enum ScanFrame {
    /// The document the frame is shaped for: width over height.
    enum Shape: CaseIterable {
        /// A payment card: ID-1, 85.6 x 54 mm.
        case card
        /// An ID card or a driver's licence: ID-1 too.
        case idCard
        /// A passport's photo page: 125 x 88 mm.
        case passport

        var ratio: CGFloat {
            switch self {
            case .card, .idCard: 85.6 / 54
            case .passport: 125.0 / 88
            }
        }

        var hint: String {
            switch self {
            case .card: tr("Fit the card in the frame")
            case .idCard: tr("Line up each side in its frame, then tap Take")
            case .passport: tr("Fit the photo page in the frame")
            }
        }

        /// The frames shown: an ID card's front and back, else one.
        var sides: [String] {
            switch self {
            case .idCard: [tr("Front"), tr("Back||of a card")]
            case .card, .passport: [""]
            }
        }
    }

    /// The frame's share of the screen's width.
    static let widthShare: CGFloat = 0.88
    /// What the crop keeps past the frame on each side, as a share of the frame's size.
    static let margin: CGFloat = 0.03

    /// The shape's frames in a view of `size`, as on Android: an ID card's
    /// front centred at 29% of the height and its back at 64%, each 80% of
    /// the width (at most 30% of the height); a passport's photo page 88% of
    /// the width centred at 45%; a card 88% of the width, centred. A single
    /// frame is at most 80% of the height.
    static func rects(in size: CGSize, shape: Shape) -> [CGRect] {
        guard size.width > 0, size.height > 0 else { return [] }
        let r = shape.ratio
        func frame(width share: CGFloat, maxHeight: CGFloat, centre: CGFloat) -> CGRect {
            var w = size.width * share
            if w / r > size.height * maxHeight { w = size.height * maxHeight * r }
            let h = w / r
            return CGRect(x: (size.width - w) / 2, y: size.height * centre - h / 2, width: w, height: h)
        }
        switch shape {
        case .idCard: return [frame(width: 0.8, maxHeight: 0.3, centre: 0.29), frame(width: 0.8, maxHeight: 0.3, centre: 0.64)]
        case .passport: return [frame(width: widthShare, maxHeight: 0.8, centre: 0.45)]
        case .card: return [frame(width: widthShare, maxHeight: 0.8, centre: 0.5)]
        }
    }

    /// A rect normalized to the camera sensor (0...1, as
    /// `AVCaptureVideoPreviewLayer.metadataOutputRectConverted(fromLayerRect:)`
    /// gives it) in the upright photo's normalized space, the photo being
    /// the sensor's image turned clockwise by `degrees` (0, 90, 180, 270;
    /// 90: a phone held upright).
    static func upright(_ r: CGRect, turnedClockwise degrees: Int) -> CGRect {
        let turn = ((degrees % 360) + 360) % 360
        func map(_ p: CGPoint) -> CGPoint {
            switch turn {
            case 90: CGPoint(x: 1 - p.y, y: p.x)
            case 180: CGPoint(x: 1 - p.x, y: 1 - p.y)
            case 270: CGPoint(x: p.y, y: 1 - p.x)
            default: p
            }
        }
        let a = map(CGPoint(x: r.minX, y: r.minY)), b = map(CGPoint(x: r.maxX, y: r.maxY))
        return CGRect(x: min(a.x, b.x), y: min(a.y, b.y), width: abs(a.x - b.x), height: abs(a.y - b.y))
    }

    /// The pixels to keep of an upright photo `width` x `height`: the
    /// normalized frame plus `margin` of its size on each side, inside the
    /// photo, on whole pixels. Nil: nothing of the frame is in the photo.
    static func crop(_ normalized: CGRect, width: Int, height: Int, margin: CGFloat = margin) -> CGRect? {
        guard width > 0, height > 0, normalized.width > 0, normalized.height > 0 else { return nil }
        let grown = normalized.insetBy(dx: -normalized.width * margin, dy: -normalized.height * margin)
        let kept = grown.intersection(CGRect(x: 0, y: 0, width: 1, height: 1))
        guard !kept.isNull, kept.width > 0, kept.height > 0 else { return nil }
        let px = CGRect(x: kept.minX * CGFloat(width), y: kept.minY * CGFloat(height),
                        width: kept.width * CGFloat(width), height: kept.height * CGFloat(height)).integral
        let r = px.intersection(CGRect(x: 0, y: 0, width: width, height: height))
        return r.width >= 1 && r.height >= 1 ? r : nil
    }

    /// The photo (any orientation tag) turned upright and cut to `crop`'s
    /// rect, as a JPEG. Nil: it could not be decoded or nothing is left.
    static func cropped(_ data: Data, sensorRect: CGRect, turnedClockwise degrees: Int) -> Data? {
        guard let src = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              let props = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any],
              let pw = props[kCGImagePropertyPixelWidth] as? Int, let ph = props[kCGImagePropertyPixelHeight] as? Int
        else { return nil }
        let opts = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                    kCGImageSourceShouldCacheImmediately: true, kCGImageSourceThumbnailMaxPixelSize: max(pw, ph)] as CFDictionary
        guard let image = CGImageSourceCreateThumbnailAtIndex(src, 0, opts),
              let rect = crop(upright(sensorRect, turnedClockwise: degrees), width: image.width, height: image.height),
              let cut = image.cropping(to: rect) else { return nil }
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, "public.jpeg" as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, cut, [kCGImageDestinationLossyCompressionQuality: 0.95] as CFDictionary)
        return CGImageDestinationFinalize(dest) ? out as Data : nil
    }
}
