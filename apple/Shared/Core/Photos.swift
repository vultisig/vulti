// Photos added to the vault (docs/APP-UI.md "Files", "Photos"): every photo,
// from the camera, the photo library or Continuity Camera, is re-encoded
// here before it is sealed. Only the pixels survive: no EXIF, GPS, TIFF,
// IPTC, XMP or maker data, and no orientation tag (the rotation is applied
// to the pixels). Everything happens in memory; nothing is written to disk
// unencrypted.
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

enum Photos {
    /// The longest side kept, in pixels. A 12 MP phone photo (4032 px)
    /// stays at its size; larger ones are scaled down.
    static let maxPixels = 4096
    /// JPEG quality of the re-encoded photo.
    static let quality = 0.85
    static let mime = "image/jpeg"

    /// `input` (JPEG, HEIC, PNG, ... as the picker gave it) as a JPEG with
    /// no metadata, at most `maxPixels` on its longest side and at most
    /// `maxFileSize()` bytes.
    static func clean(_ input: Data, maxPixels: Int = maxPixels) throws -> Data {
        guard let source = CGImageSourceCreateWithData(input as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              CGImageSourceGetCount(source) > 0 else { throw PhotoError.notAnImage }
        let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any] ?? [:]
        let longest = max(props[kCGImagePropertyPixelWidth] as? Int ?? 0, props[kCGImagePropertyPixelHeight] as? Int ?? 0)
        var side = longest > 0 ? min(longest, maxPixels) : maxPixels
        while side >= 256 {
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                // Turns the pixels the way the orientation tag said, so the tag can go.
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: side,
                kCGImageSourceShouldCacheImmediately: true,
            ]
            guard let decoded = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
                throw PhotoError.notAnImage
            }
            let image = opaque(decoded) ?? decoded
            let out = NSMutableData()
            guard let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil) else {
                throw PhotoError.notAnImage
            }
            // A bare CGImage carries no metadata, and none is given here.
            CGImageDestinationAddImage(dest, image, [kCGImageDestinationLossyCompressionQuality: quality] as CFDictionary)
            guard CGImageDestinationFinalize(dest) else { throw PhotoError.notAnImage }
            // ImageIO still writes a small EXIF block of its own (size and
            // colour space): every metadata segment goes.
            let jpeg = try strip(out as Data)
            if UInt64(jpeg.count) <= maxFileSize() { return jpeg }
            side = side * 3 / 4
        }
        throw FileError.tooLarge
    }

    /// `jpeg` without its metadata: every APP1 to APP15 segment (EXIF, XMP,
    /// IPTC, MPF, ...) except an ICC colour profile, and every comment. APP0
    /// (JFIF) and the image itself are kept byte for byte. The same rule as
    /// Android's `PhotoClean.strip`.
    static func strip(_ jpeg: Data) throws -> Data {
        let b = [UInt8](jpeg)
        guard b.count >= 4, b[0] == 0xFF, b[1] == 0xD8 else { throw PhotoError.notAnImage }
        var out = Data([0xFF, 0xD8])
        var i = 2
        let icc = Array("ICC_PROFILE\0".utf8)
        while true {
            guard i + 1 < b.count, b[i] == 0xFF else { throw PhotoError.notAnImage }
            let marker = b[i + 1]
            if marker == 0xFF { i += 1; continue }
            if marker == 0xD9 { out.append(contentsOf: b[i..<(i + 2)]); return out }
            if marker == 0x01 || (0xD0...0xD7).contains(marker) { out.append(contentsOf: b[i..<(i + 2)]); i += 2; continue }
            guard i + 3 < b.count else { throw PhotoError.notAnImage }
            let len = Int(b[i + 2]) << 8 | Int(b[i + 3])
            guard len >= 2, i + 2 + len <= b.count else { throw PhotoError.notAnImage }
            let isICC = marker == 0xE2 && len - 2 >= icc.count && Array(b[(i + 4)..<(i + 4 + icc.count)]) == icc
            let keep = marker == 0xE0 || isICC || !((0xE1...0xEF).contains(marker) || marker == 0xFE)
            if keep { out.append(contentsOf: b[i..<(i + 2 + len)]) }
            i += 2 + len
            if marker == 0xDA {
                out.append(contentsOf: b[i...])
                return out
            }
        }
    }

    /// A JPEG has no alpha: transparent parts go white rather than black.
    private static func opaque(_ image: CGImage) -> CGImage? {
        switch image.alphaInfo {
        case .none, .noneSkipFirst, .noneSkipLast: return nil
        default: break
        }
        guard let ctx = CGContext(data: nil, width: image.width, height: image.height, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                  bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        let rect = CGRect(x: 0, y: 0, width: image.width, height: image.height)
        ctx.setFillColor(CGColor(red: 1, green: 1, blue: 1, alpha: 1)) // colours: ok, white paper
        ctx.fill(rect)
        ctx.draw(image, in: rect)
        return ctx.makeImage()
    }

    /// "Photo 2026-11-28 140312.jpg", with "-2", "-3", ... for the later
    /// photos of one pick.
    static func name(at date: Date = Date(), index: Int = 0) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd HHmmss"
        return "Photo \(f.string(from: date))\(index > 0 ? "-\(index + 1)" : "").jpg"
    }

    /// True for a file entry that is shown as an image in its detail.
    static func isImage(_ f: FileRef) -> Bool {
        if f.mime.lowercased().hasPrefix("image/") { return true }
        let ext = (f.name as NSString).pathExtension.lowercased()
        return ["jpg", "jpeg", "png", "gif", "heic", "heif", "webp", "tif", "tiff", "bmp"].contains(ext)
    }

    /// The image properties ImageIO reads from `data` (the harness checks
    /// that nothing identifying is left).
    static func properties(_ data: Data) -> [CFString: Any] {
        guard let s = CGImageSourceCreateWithData(data as CFData, nil) else { return [:] }
        return CGImageSourceCopyPropertiesAtIndex(s, 0, nil) as? [CFString: Any] ?? [:]
    }
}

enum PhotoError: Error, LocalizedError {
    case notAnImage

    var errorDescription: String? { tr("That photo could not be read.") }
}
