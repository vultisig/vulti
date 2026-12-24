// Draws the Vulti logo (a cream shield with a keyhole on Vulti gold) and
// writes every icon the apps use:
//   apple/Mac/Assets.xcassets/AppIcon.appiconset     macOS, 16-1024
//   apple/Phone/Assets.xcassets/AppIcon.appiconset   iOS, 1024 (opaque)
//   apple/Watch/Assets.xcassets/AppIcon.appiconset   watchOS, 1024 (opaque)
//   extension/icons/icon-{16,32,48,128}.png          browser extension
//   site/logo.png                                    landing page, 512 (as macOS)
// Android uses the same shapes as vector drawables (res/drawable/ic_launcher_*.xml).
//
//   swift scripts/make-icons.swift            (from the repo root)
import AppKit
import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

let root = URL(fileURLWithPath: FileManager.default.currentDirectoryPath)

// Brand colours: Vulti gold, from the apps' palette (Android ui/Theme.kt,
// apple/Shared/UI/Common.swift Palette).
func rgb(_ v: UInt32) -> CGColor {
    CGColor(srgbRed: CGFloat((v >> 16) & 0xFF) / 255, green: CGFloat((v >> 8) & 0xFF) / 255,
            blue: CGFloat(v & 0xFF) / 255, alpha: 1)
}
let goldTop = rgb(0xF0C180)    // the palette's seed
let goldBottom = rgb(0x7D581D) // primary (light)
let cream = rgb(0xFFF8F2)      // onPrimary (light)
let brown = rgb(0x563B0F)      // onPrimary (dark): the keyhole

/// (x, y) of the 100 x 100 design, placed in `r`.
func point(_ x: CGFloat, _ y: CGFloat, in r: CGRect) -> CGPoint {
    CGPoint(x: r.minX + x / 100 * r.width, y: r.minY + y / 100 * r.height)
}

/// The shield in a 100 x 100 box (y down), as in the Android vectors.
func shieldPath(in r: CGRect) -> CGPath {
    let p = { (x: CGFloat, y: CGFloat) in point(x, y, in: r) }
    let path = CGMutablePath()
    path.move(to: p(50, 10))
    path.addLine(to: p(84, 22))
    path.addLine(to: p(84, 46))
    path.addCurve(to: p(50, 92), control1: p(84, 68), control2: p(70, 84))
    path.addCurve(to: p(16, 46), control1: p(30, 84), control2: p(16, 68))
    path.addLine(to: p(16, 22))
    path.closeSubpath()
    return path
}

/// The keyhole: a circle and a tapered stem.
func keyholePath(in r: CGRect) -> CGPath {
    let p = { (x: CGFloat, y: CGFloat) in point(x, y, in: r) }
    let path = CGMutablePath()
    let c = p(50, 44), radius = 8 / 100 * r.width
    path.addEllipse(in: CGRect(x: c.x - radius, y: c.y - radius, width: radius * 2, height: radius * 2))
    path.move(to: p(46, 48))
    path.addLine(to: p(54, 48))
    path.addLine(to: p(56.5, 68))
    path.addLine(to: p(43.5, 68))
    path.closeSubpath()
    return path
}

enum Style {
    case fullBleed      // iOS: square, opaque; the system rounds it
    case macSquircle    // macOS: rounded square with margin and shadow
    case badge          // browser toolbar: gold shield alone, transparent
}

func render(_ size: Int, _ style: Style) -> CGImage {
    let s = CGFloat(size)
    let ctx = CGContext(data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0,
                        space: CGColorSpace(name: CGColorSpace.sRGB)!,
                        bitmapInfo: style == .fullBleed ? CGImageAlphaInfo.noneSkipLast.rawValue
                                                        : CGImageAlphaInfo.premultipliedLast.rawValue)!
    // Draw with y down, like the 100 x 100 design.
    ctx.translateBy(x: 0, y: s)
    ctx.scaleBy(x: 1, y: -1)
    let gradient = CGGradient(colorsSpace: nil, colors: [goldTop, goldBottom] as CFArray, locations: [0, 1])!

    switch style {
    case .fullBleed, .macSquircle:
        var tile = CGRect(x: 0, y: 0, width: s, height: s)
        if style == .macSquircle {
            // Apple's macOS grid: an 824 tile in a 1024 canvas.
            tile = tile.insetBy(dx: s * 100 / 1024, dy: s * 100 / 1024)
            let shape = CGPath(roundedRect: tile, cornerWidth: tile.width * 0.2237, cornerHeight: tile.width * 0.2237, transform: nil)
            ctx.saveGState()
            ctx.setShadow(offset: CGSize(width: 0, height: -s * 0.01), blur: s * 0.02,
                          color: CGColor(gray: 0, alpha: 0.3))
            ctx.addPath(shape)
            ctx.setFillColor(goldBottom)
            ctx.fillPath()
            ctx.restoreGState()
            ctx.addPath(shape)
            ctx.clip()
        }
        ctx.drawLinearGradient(gradient, start: CGPoint(x: 0, y: tile.minY), end: CGPoint(x: 0, y: tile.maxY), options: [])
        ctx.resetClip()
        let shield = tile.insetBy(dx: tile.width * 0.16, dy: tile.width * 0.16)
        ctx.addPath(shieldPath(in: shield))
        ctx.setFillColor(cream)
        ctx.fillPath()
        ctx.addPath(keyholePath(in: shield))
        ctx.setFillColor(brown)
        ctx.fillPath()

    case .badge:
        let shield = CGRect(x: 0, y: 0, width: s, height: s)
        ctx.saveGState()
        ctx.addPath(shieldPath(in: shield))
        ctx.clip()
        ctx.drawLinearGradient(gradient, start: .zero, end: CGPoint(x: 0, y: s), options: [])
        ctx.restoreGState()
        ctx.addPath(keyholePath(in: shield))
        ctx.setFillColor(cream)
        ctx.fillPath()
    }
    return ctx.makeImage()!
}

func write(_ image: CGImage, _ path: String) throws {
    let url = root.appendingPathComponent(path)
    try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
    let dest = CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil)!
    CGImageDestinationAddImage(dest, image, nil)
    guard CGImageDestinationFinalize(dest) else { throw CocoaError(.fileWriteUnknown) }
}

func writeJSON(_ object: Any, _ path: String) throws {
    let data = try JSONSerialization.data(withJSONObject: object, options: [.prettyPrinted, .sortedKeys])
    try data.write(to: root.appendingPathComponent(path))
}

let info = ["author": "xcode", "version": 1] as [String: Any]

// macOS
let mac = "apple/Mac/Assets.xcassets"
var macImages: [[String: String]] = []
for pt in [16, 32, 128, 256, 512] {
    for scale in [1, 2] {
        let file = "icon_\(pt)x\(pt)\(scale == 2 ? "@2x" : "").png"
        try write(render(pt * scale, .macSquircle), "\(mac)/AppIcon.appiconset/\(file)")
        macImages.append(["idiom": "mac", "size": "\(pt)x\(pt)", "scale": "\(scale)x", "filename": file])
    }
}
try writeJSON(["images": macImages, "info": info], "\(mac)/AppIcon.appiconset/Contents.json")
try writeJSON(["info": info], "\(mac)/Contents.json")

// iOS: one 1024 image, opaque; the system makes the other sizes.
let phone = "apple/Phone/Assets.xcassets"
try write(render(1024, .fullBleed), "\(phone)/AppIcon.appiconset/icon-1024.png")
try writeJSON(["images": [["idiom": "universal", "platform": "ios", "size": "1024x1024", "filename": "icon-1024.png"]],
               "info": info], "\(phone)/AppIcon.appiconset/Contents.json")
try writeJSON(["info": info], "\(phone)/Contents.json")

// watchOS: the same image; the system cuts it round.
let watch = "apple/Watch/Assets.xcassets"
try write(render(1024, .fullBleed), "\(watch)/AppIcon.appiconset/icon-1024.png")
try writeJSON(["images": [["idiom": "universal", "platform": "watchos", "size": "1024x1024", "filename": "icon-1024.png"]],
               "info": info], "\(watch)/AppIcon.appiconset/Contents.json")
try writeJSON(["info": info], "\(watch)/Contents.json")

// Browser extension
for size in [16, 32, 48, 128] {
    try write(render(size, .badge), "extension/icons/icon-\(size).png")
}

// The landing page's logo and favicon.
try write(render(512, .macSquircle), "site/logo.png")
print("icons written")
