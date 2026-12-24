// The emergency key's picture as files (docs/APP-PROTOCOL.md "The emergency
// key", "The picture"): RGBA from the core to a PNG with no metadata, and
// any image the user picks (PNG, JPEG, HEIC, a screenshot) back to RGBA for
// the core to read. All in memory: no temporary files.
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

enum PictureCodec {
    /// A CGImage of opaque RGBA pixels, `width` x `height`, sRGB.
    static func image(rgba: Data, width: Int, height: Int) -> CGImage? {
        guard rgba.count == width * height * 4, let provider = CGDataProvider(data: rgba as CFData),
              let space = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
        return CGImage(width: width, height: height, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: width * 4,
                       space: space, bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.noneSkipLast.rawValue),
                       provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent)
    }

    /// The picture as PNG: pixels and the sRGB profile, nothing else (no
    /// location, camera, dates or software tags).
    static func png(_ image: CGImage) -> Data? {
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, nil)
        guard CGImageDestinationFinalize(dest) else { return nil }
        return stripped(out as Data)
    }

    /// What a picture made here is sent to the other devices as
    /// (APP-PROTOCOL.md "The picture on every device"): a JPEG at quality
    /// 0.9, a fifth of the PNG or less, which holds the key as well. No
    /// metadata is added.
    static func jpeg(_ image: CGImage) -> Data? {
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.jpeg.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, [kCGImageDestinationLossyCompressionQuality: 0.9] as CFDictionary)
        guard CGImageDestinationFinalize(dest) else { return nil }
        return out as Data
    }

    /// `data` begins as a PNG file does.
    static func isPNG(_ data: Data) -> Bool {
        data.count > 8 && data.prefix(4) == Data([0x89, 0x50, 0x4E, 0x47])
    }

    /// The chunks a PNG of the picture keeps: the image and its colour.
    /// ImageIO adds an `eXIf` chunk on its own; that and any text, time or
    /// other ancillary chunk is dropped.
    static let keptChunks: Set<String> = ["IHDR", "PLTE", "IDAT", "IEND", "sRGB", "iCCP", "gAMA", "cHRM"]

    static func stripped(_ png: Data) -> Data? {
        let b = [UInt8](png)
        guard b.count > 8, b[0 ..< 8].elementsEqual([0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A]) else { return nil }
        var out = Data(b[0 ..< 8])
        var i = 8
        while i + 12 <= b.count {
            let len = Int(b[i]) << 24 | Int(b[i + 1]) << 16 | Int(b[i + 2]) << 8 | Int(b[i + 3])
            guard len >= 0, i + 12 + len <= b.count else { return nil }
            let type = String(bytes: b[i + 4 ..< i + 8], encoding: .ascii) ?? ""
            if keptChunks.contains(type) { out.append(contentsOf: b[i ..< i + 12 + len]) }
            i += 12 + len
            if type == "IEND" { break }
        }
        return out
    }

    /// The core's RGBA as PNG data.
    static func png(rgba: Data, size: Int) -> Data? {
        image(rgba: rgba, width: size, height: size).flatMap(png)
    }

    /// Any image file's pixels as opaque sRGB RGBA (upright, at most 4096
    /// pixels on the long side), or nil if it is not an image.
    static func rgba(from data: Data) -> (rgba: Data, width: Int, height: Int)? {
        guard let src = CGImageSourceCreateWithData(data as CFData, nil), CGImageSourceGetCount(src) > 0,
              let props = CGImageSourceCopyPropertiesAtIndex(src, 0, nil) as? [CFString: Any],
              let w = props[kCGImagePropertyPixelWidth] as? Int, let h = props[kCGImagePropertyPixelHeight] as? Int,
              w > 0, h > 0 else { return nil }
        let opts: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                     kCGImageSourceCreateThumbnailWithTransform: true,
                                     kCGImageSourceThumbnailMaxPixelSize: min(max(w, h), 4096),
                                     kCGImageSourceShouldCacheImmediately: true]
        guard let image = CGImageSourceCreateThumbnailAtIndex(src, 0, opts as CFDictionary) else { return nil }
        let (iw, ih) = (image.width, image.height)
        var pixels = Data(count: iw * ih * 4)
        let drawn: Bool = pixels.withUnsafeMutableBytes { buf in
            guard let space = CGColorSpace(name: CGColorSpace.sRGB),
                  let ctx = CGContext(data: buf.baseAddress, width: iw, height: ih, bitsPerComponent: 8, bytesPerRow: iw * 4,
                                      space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
            ctx.setFillColor(CGColor(srgbRed: 1, green: 1, blue: 1, alpha: 1))
            ctx.fill(CGRect(x: 0, y: 0, width: iw, height: ih))
            ctx.interpolationQuality = .none
            ctx.draw(image, in: CGRect(x: 0, y: 0, width: iw, height: ih))
            return true
        }
        return drawn ? (pixels, iw, ih) : nil
    }
}
