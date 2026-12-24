// Renders an HTML file to a PNG at an exact pixel size with WebKit, for the
// store graphics (docs/store/assets/play/feature-graphic.png).
//
//   swift scripts/shots/render-html.swift page.html out.png 1024 500
import AppKit
import WebKit
import ImageIO

let a = CommandLine.arguments
let page = URL(fileURLWithPath: a[1]), out = URL(fileURLWithPath: a[2])
let w = CGFloat(Double(a[3])!), h = CGFloat(Double(a[4])!)

final class Loader: NSObject, WKNavigationDelegate {
    func webView(_ web: WKWebView, didFinish _: WKNavigation!) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) {
            let c = WKSnapshotConfiguration()
            c.rect = CGRect(x: 0, y: 0, width: w, height: h)
            c.snapshotWidth = NSNumber(value: Double(w)) // 1 px per CSS px
            web.takeSnapshot(with: c) { img, err in
                guard let img, let tiff = img.tiffRepresentation, let rep = NSBitmapImageRep(data: tiff) else {
                    print("snapshot failed: \(String(describing: err))"); exit(1)
                }
                // Opaque PNG at w x h (the snapshot is at the screen's scale):
                // Play refuses alpha in the feature graphic.
                let cg = rep.cgImage!
                let ctx = CGContext(data: nil, width: Int(w), height: Int(h), bitsPerComponent: 8, bytesPerRow: 0,
                                    space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                    bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
                ctx.interpolationQuality = .high
                ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
                let dest = CGImageDestinationCreateWithURL(out as CFURL, "public.png" as CFString, 1, nil)!
                CGImageDestinationAddImage(dest, ctx.makeImage()!, nil)
                CGImageDestinationFinalize(dest)
                exit(0)
            }
        }
    }
}
let app = NSApplication.shared
// Light, whatever the Mac is set to: pages that follow prefers-color-scheme render light.
app.appearance = NSAppearance(named: .aqua)
let web = WKWebView(frame: NSRect(x: 0, y: 0, width: w, height: h))
// WebKit draws only into a window: an offscreen one, at 1x.
let window = NSWindow(contentRect: NSRect(x: -20000, y: -20000, width: w, height: h),
                      styleMask: .borderless, backing: .buffered, defer: false)
window.contentView = web
window.orderBack(nil)
let loader = Loader()
web.navigationDelegate = loader
web.loadFileURL(page, allowingReadAccessTo: URL(fileURLWithPath: "/"))
app.run()
