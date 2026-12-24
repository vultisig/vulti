// Small views and helpers shared by the Mac and iPhone apps.
import CoreImage.CIFilterBuiltins
import SwiftUI
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// The one prominent button of a screen.
struct Primary: View {
    let title: String
    let action: () -> Void
    init(_ title: String, action: @escaping () -> Void) {
        self.title = title
        self.action = action
    }
    var body: some View {
        Button(title, action: action).buttonStyle(PrimaryStyle())
    }
}

/// The way out of a screen (Cancel, Not now): a gold word under the
/// Primary, smaller than it, the same on every screen of a flow.
struct Quiet: View {
    let title: String
    var width: CGFloat = PageButton.width
    let action: () -> Void
    init(_ title: String, width: CGFloat = PageButton.width, action: @escaping () -> Void) {
        self.title = title
        self.width = width
        self.action = action
    }
    var body: some View {
        Button(title, role: .cancel, action: action)
            .buttonStyle(.press)
            .font(.body.weight(.medium))
            .foregroundStyle(Palette.primary)
            // Longer in some languages: smaller letters before a second line.
            .lineLimit(1).minimumScaleFactor(0.65)
            .frame(width: width, height: 44)
            .contentShape(Rectangle())
    }
}

/// One line saying what to do now, and an optional smaller line of help.
struct Guide: View {
    let title: String
    var hint: String?
    var body: some View {
        VStack(spacing: 6) {
            if !title.isEmpty { Text(title).font(.title2.weight(.semibold)) }
            if let hint { Hint(hint) }
        }
        .multilineTextAlignment(.center)
    }
}

/// A round gold mark at the top of a screen: what the screen is about at a glance.
struct Badge: View {
    let systemImage: String
    var body: some View {
        Image(systemName: systemImage)
            .font(.system(size: 34, weight: .semibold))
            .foregroundStyle(Palette.onPrimaryContainer)
            .frame(width: 84, height: 84)
            .background(Palette.primaryContainer, in: Circle())
            .accessibilityHidden(true)
    }
}

struct Hint: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).font(.callout).foregroundStyle(Palette.onSurfaceVariant).multilineTextAlignment(.center)
    }
}

/// A Vulti code, drawn to be looked at: round dots, rounded corner
/// squares and the Vulti shield in the middle, dark on a white card (a
/// light quiet zone in dark mode too). Error correction Q leaves room for
/// the shield, which covers about 3% of the code.
struct QRImage: View {
    let text: String
    var body: some View {
        if let m = QRMatrix(text) {
            GeometryReader { geo in
                let side = min(geo.size.width, geo.size.height)
                ZStack {
                    Canvas { ctx, size in m.draw(in: ctx, side: min(size.width, size.height)) }
                    VultiMark()
                        .padding(side * 0.02)
                        .frame(width: side * 0.2, height: side * 0.2)
                        .background(Color.white, in: RoundedRectangle(cornerRadius: side * 0.04))
                }
                .frame(width: side, height: side)
            }
            .aspectRatio(1, contentMode: .fit)
            .padding(18)
            .background(Color.white, in: RoundedRectangle(cornerRadius: 20))
            .overlay(RoundedRectangle(cornerRadius: 20).stroke(Palette.primary.opacity(0.35), lineWidth: 1))
            .shadow(color: .black.opacity(0.12), radius: 14, y: 6)
            // A white card in both modes: the shield's keyhole stays white, its gold the light one.
            .environment(\.colorScheme, .light)
            .frame(maxWidth: 360, maxHeight: 360)
            .accessibilityElement()
            .accessibilityLabel(tr("Vulti code"))
        }
    }

    /// The plain code, one pixel a module (for an image to save).
    static func render(_ text: String) -> CGImage? { QRMatrix.image(text) }
}

/// A QR code's modules, read from Core Image's code.
struct QRMatrix {
    let n: Int
    let dark: [Bool]

    static let ink = Color(red: 0x1F / 255, green: 0x18 / 255, blue: 0x10 / 255)

    static func image(_ text: String) -> CGImage? {
        let f = CIFilter.qrCodeGenerator()
        // A Vulti code is drawn under its vulti.org link, so the phone's
        // Camera app opens Vulti with it.
        f.message = Data(qrLink(text: text).utf8)
        f.correctionLevel = "Q"
        guard let out = f.outputImage else { return nil }
        return CIContext().createCGImage(out, from: out.extent)
    }

    init?(_ text: String) {
        guard let cg = Self.image(text) else { return nil }
        let w = cg.width, h = cg.height
        var px = [UInt8](repeating: 255, count: w * h)
        guard let ctx = CGContext(data: &px, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w,
                                  space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue)
        else { return nil }
        ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
        // The code may come with a light border: keep the dark modules' square.
        var lo = w, hi = -1
        for y in 0..<h { for x in 0..<w where px[y * w + x] < 128 { lo = min(lo, x, y); hi = max(hi, x, y) } }
        guard hi >= lo else { return nil }
        n = hi - lo + 1
        var d = [Bool](repeating: false, count: n * n)
        for y in 0..<n { for x in 0..<n { d[y * n + x] = px[(y + lo) * w + (x + lo)] < 128 } }
        dark = d
    }

    func isDark(_ x: Int, _ y: Int) -> Bool { dark[y * n + x] }

    /// In one of the three 7x7 corner squares.
    func inFinder(_ x: Int, _ y: Int) -> Bool {
        (x < 7 && y < 7) || (x >= n - 7 && y < 7) || (x < 7 && y >= n - 7)
    }

    /// Under the shield in the middle: left light, so it reads as a gap.
    func inMiddle(_ x: Int, _ y: Int) -> Bool {
        let half = Double(n) * 0.11, c = Double(n) / 2
        return abs(Double(x) + 0.5 - c) < half && abs(Double(y) + 0.5 - c) < half
    }

    func draw(in ctx: GraphicsContext, side: CGFloat) {
        let u = side / CGFloat(n)
        var dots = Path()
        for y in 0..<n {
            for x in 0..<n where isDark(x, y) && !inFinder(x, y) && !inMiddle(x, y) {
                // Touching squares, slightly rounded: round dots with gaps read badly on a webcam.
                dots.addRoundedRect(in: CGRect(x: CGFloat(x) * u, y: CGFloat(y) * u, width: u, height: u),
                                    cornerSize: CGSize(width: u * 0.3, height: u * 0.3))
            }
        }
        ctx.fill(dots, with: .color(Self.ink))
        for (fx, fy) in [(0, 0), (n - 7, 0), (0, n - 7)] {
            let o = CGPoint(x: CGFloat(fx) * u, y: CGFloat(fy) * u)
            let outer = CGRect(origin: o, size: CGSize(width: 7 * u, height: 7 * u))
            var ring = Path(roundedRect: outer, cornerRadius: u * 2)
            ring.addPath(Path(roundedRect: outer.insetBy(dx: u, dy: u), cornerRadius: u * 1.3))
            ctx.fill(ring, with: .color(Self.ink), style: FillStyle(eoFill: true))
            ctx.fill(Path(roundedRect: outer.insetBy(dx: 2 * u, dy: 2 * u), cornerRadius: u), with: .color(Self.ink))
        }
    }
}

// MARK: lattice

/// The home screen's faint grid: even gold lines, a square every 40
/// points, across the whole screen (edge to edge, under the bars too).
/// It does not move and is not read aloud.
struct Lattice: View {
    @Environment(\.colorScheme) private var scheme
    static let cell: CGFloat = 40

    var body: some View {
        Canvas { ctx, size in
            ctx.stroke(Self.grid(size), with: .color(Palette.primary.opacity(scheme == .dark ? 0.06 : 0.08)),
                       lineWidth: 0.75)
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }

    /// The lines, centred so the grid sits the same on both sides.
    static func grid(_ size: CGSize) -> Path {
        var p = Path()
        let x0 = (size.width / 2).truncatingRemainder(dividingBy: cell)
        let y0 = (size.height / 2).truncatingRemainder(dividingBy: cell)
        var x = x0
        while x <= size.width { p.move(to: CGPoint(x: x, y: 0)); p.addLine(to: CGPoint(x: x, y: size.height)); x += cell }
        var y = y0
        while y <= size.height { p.move(to: CGPoint(x: 0, y: y)); p.addLine(to: CGPoint(x: size.width, y: y)); y += cell }
        return p
    }
}

/// Green dot "Linked to <name> (local)" (or "(direct)", "(relay)") or grey dot
/// "Not linked", and "Synced <time>".
struct LinkStatus: View {
    let linkedTo: String?
    let lastSync: Date?
    var body: some View {
        VStack(spacing: 2) {
            HStack(spacing: 6) {
                Circle().fill(linkedTo == nil ? Color.gray : Color.green).frame(width: 8, height: 8)
                Text(linkedTo.map { tr("Linked to {0}", $0) } ?? tr("Not linked"))
            }
            .font(.caption)
            if let lastSync {
                Text(tr("Synced {0}", lastSync.formatted(date: .omitted, time: .shortened)))
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
        .accessibilityElement(children: .combine)
    }
}

/// A value with a copy icon; `secret` values are masked until revealed.
struct CopyRow: View {
    let label: String
    let value: String
    var secret = false
    @State private var reveal = false

    var body: some View {
        LabeledContent(label) {
            HStack(spacing: 10) {
                Text(secret && !reveal ? String(repeating: "•", count: 10) : value)
                    .font(secret ? .body.monospaced() : .body)
                    .lineLimit(1)
                    .truncationMode(.middle)
                    .textSelection(.enabled)
                if secret {
                    Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                        .buttonStyle(.press)
                        .foregroundStyle(Palette.primary)
                        .accessibilityLabel(reveal ? tr("Hide") : tr("Reveal"))
                }
                Button { Clipboard.copy(value, secret: secret) } label: { Image(systemName: "doc.on.doc") }
                    .buttonStyle(.press)
                    .foregroundStyle(Palette.primary)
                    .accessibilityLabel(tr("Copy {0}", Words.inline(label)))
            }
        }
    }
}

extension View {
    /// A text field for a site, username or password: no capitals or
    /// corrections.
    func plainEntry() -> some View {
        #if os(iOS)
        return self.textInputAutocapitalization(.never).autocorrectionDisabled()
        #else
        return self.autocorrectionDisabled()
        #endif
    }
}

// MARK: palette

/// Vulti's colours, the same roles and values as the Android app
/// (android/.../ui/Theme.kt): Material 3 in warm amber, light and dark.
///
/// The accent and the surfaces tinted with it are the colour of the home in
/// front (docs/APP-UI.md "Homes": "The colour is the app's colour"): gold
/// is the values the app always had, and each of the other seven is the
/// same set turned to its hue at the same luminance, so every pair keeps
/// gold's contrast (text on the accent 6:1, the accent on the surface 6:1
/// in light and 11:1 in dark; 4.5:1 is the floor).
enum Palette {
    /// One home colour's values, each for light and dark.
    struct Tones {
        let primary, onPrimary, primaryContainer, onPrimaryContainer: Color
        let surface, onSurface, onSurfaceVariant, outlineVariant, surfaceContainer, surfaceContainerHigh: Color

        init(primary: (UInt32, UInt32), onPrimary: (UInt32, UInt32), primaryContainer: (UInt32, UInt32),
             onPrimaryContainer: (UInt32, UInt32), surface: (UInt32, UInt32), onSurface: (UInt32, UInt32),
             onSurfaceVariant: (UInt32, UInt32), outlineVariant: (UInt32, UInt32), surfaceContainer: (UInt32, UInt32),
             surfaceContainerHigh: (UInt32, UInt32)) {
            func c(_ v: (UInt32, UInt32)) -> Color { Color(light: v.0, dark: v.1) }
            self.primary = c(primary); self.onPrimary = c(onPrimary)
            self.primaryContainer = c(primaryContainer); self.onPrimaryContainer = c(onPrimaryContainer)
            self.surface = c(surface); self.onSurface = c(onSurface); self.onSurfaceVariant = c(onSurfaceVariant)
            self.outlineVariant = c(outlineVariant); self.surfaceContainer = c(surfaceContainer)
            self.surfaceContainerHigh = c(surfaceContainerHigh)
        }
    }

    private static let all: [HomeColour: Tones] = [
        .gold: Tones(primary: (0x7D581D, 0xE9C088), onPrimary: (0xFFF8F2, 0x563B0F), primaryContainer: (0xFFCC85, 0x6A4D20), onPrimaryContainer: (0x644206, 0xFFDEB4), surface: (0xFFF8F4, 0x120D08), onSurface: (0x3A3125, 0xF3E3D1), onSurfaceVariant: (0x695D4F, 0xB7A998), outlineVariant: (0xBEB09F, 0x514639), surfaceContainer: (0xFAECDD, 0x1F1810), surfaceContainerHigh: (0xF5E6D6, 0x261E15)),
        .teal: Tones(primary: (0x206967, 0x69D8D4), onPrimary: (0xE9FDFD, 0x124846), primaryContainer: (0x1AECE5, 0x225B59), onPrimaryContainer: (0x0B524F, 0x85F5F1), surface: (0xEAFDFD, 0x080F0F), onSurface: (0x253535, 0xC8EDEB), onSurfaceVariant: (0x4E6362, 0x95B0B0), outlineVariant: (0x9CB8B7, 0x384B4B), surfaceContainer: (0xD2F5F4, 0x101B1B), surfaceContainerHigh: (0xCDEFEE, 0x142221)),
        .blue: Tones(primary: (0x2A5FA5, 0xADC9EE), onPrimary: (0xF6FAFF, 0x174075), primaryContainer: (0xBAD7FD, 0x2C5387), onPrimaryContainer: (0x0D4792, 0xD2E5FE), surface: (0xF6FAFF, 0x0A0E14), onSurface: (0x2A3340, 0xDBE7F5), onSurfaceVariant: (0x55606F, 0xA0ACBC), outlineVariant: (0xA7B3C3, 0x3E4957), surfaceContainer: (0xE6EFFB, 0x131A23), surfaceContainerHigh: (0xDFE9F6, 0x18202A)),
        .violet: Tones(primary: (0x753EC9, 0xD2BEF0), onPrimary: (0xFBF8FF, 0x512297), primaryContainer: (0xE0CCFC, 0x653AA5), onPrimaryContainer: (0x5A16C1, 0xEADEFD), surface: (0xFBF8FF, 0x110C18), onSurface: (0x372E45, 0xEAE2F6), onSurfaceVariant: (0x655A75, 0xB1A7BF), outlineVariant: (0xB8AEC6, 0x4D435C), surfaceContainer: (0xF2ECFB, 0x1D1628), surfaceContainerHigh: (0xEDE5F7, 0x241C2F)),
        .magenta: Tones(primary: (0xA13183, 0xECB7DE), onPrimary: (0xFEF7FC, 0x711D5B), primaryContainer: (0xFAC5EC, 0x86326F), onPrimaryContainer: (0x871368, 0xFCD9F3), surface: (0xFEF7FC, 0x150B12), onSurface: (0x402C3B, 0xF4E0EF), onSurfaceVariant: (0x705869, 0xBCA4B6), outlineVariant: (0xC3ABBD, 0x574151), surfaceContainer: (0xFAE9F6, 0x24141F), surfaceContainerHigh: (0xF6E3F1, 0x2B1A26)),
        .red: Tones(primary: (0xA93830, 0xEEBAB7), onPrimary: (0xFFF8F7, 0x78211B), primaryContainer: (0xFCC8C5, 0x8C3731), onPrimaryContainer: (0x901910, 0xFDDBD9), surface: (0xFFF8F7, 0x160B0A), onSurface: (0x422D2C, 0xF5E1DF), onSurfaceVariant: (0x715958, 0xBDA6A4), outlineVariant: (0xC4ADAB, 0x594241), surfaceContainer: (0xFBEBE9, 0x241514), surfaceContainerHigh: (0xF7E4E3, 0x2C1B1A)),
        .green: Tones(primary: (0x246C33, 0x80DA92), onPrimary: (0xEEFDF1, 0x154A1F), primaryContainer: (0x6AEE84, 0x255D30), onPrimaryContainer: (0x0E551C, 0xA6F5B6), surface: (0xEEFDF1, 0x08100A), onSurface: (0x263629, 0xCEEDD4), onSurfaceVariant: (0x506454, 0x98B19D), outlineVariant: (0x9FB8A4, 0x3A4C3D), surfaceContainer: (0xD9F5DF, 0x101C13), surfaceContainerHigh: (0xD3F0D8, 0x152218)),
        .grey: Tones(primary: (0x5C5F66, 0xC5C7CB), onPrimary: (0xF9F9FA, 0x3E4045), primaryContainer: (0xD2D5D9, 0x505257), onPrimaryContainer: (0x454950, 0xE2E3E6), surface: (0xF9F9FA, 0x0E0E0E), onSurface: (0x323234, 0xE5E5E7), onSurfaceVariant: (0x5E5F60, 0xAAABAD), outlineVariant: (0xB1B2B4, 0x474849), surfaceContainer: (0xEDEEEF, 0x19191A), surfaceContainerHigh: (0xE8E8EA, 0x1F1F20)),
    ]

    static func tones(_ c: HomeColour) -> Tones { all[c] ?? all[.gold]! }

    /// The colour of the home in front (the open vault's home while
    /// unlocked): set by the model, on the main thread, before the views
    /// are drawn again (`RootView` is rebuilt when it changes).
    nonisolated(unsafe) private(set) static var colour: HomeColour = .gold
    nonisolated(unsafe) private static var now: Tones = tones(.gold)

    static func use(_ c: HomeColour) {
        guard c != colour else { return }
        colour = c
        now = tones(c)
    }

    static var primary: Color { now.primary }
    static var onPrimary: Color { now.onPrimary }
    static var primaryContainer: Color { now.primaryContainer }
    static var onPrimaryContainer: Color { now.onPrimaryContainer }
    static var surface: Color { now.surface }
    static var onSurface: Color { now.onSurface }
    static var onSurfaceVariant: Color { now.onSurfaceVariant }
    static var outlineVariant: Color { now.outlineVariant }
    static var surfaceContainer: Color { now.surfaceContainer }
    static var surfaceContainerHigh: Color { now.surfaceContainerHigh }
    static let error = Color(light: 0xA73B21, dark: 0xF97758)
    /// "Needs a look" (pending saves, warnings), as on Android: amber in the
    /// gold vault, the vault's own accent in any other, where amber would
    /// read as the gold vault's. The icon beside it says that it is a warning.
    static var review: Color { colour == .gold ? amber : primary }
    private static let amber = Color(light: 0x9A5B00, dark: 0xFFB951)
    /// The "shared" row label: green, others get it (as on Android).
    static let shared = Color(light: 0x1E8E3E, dark: 0x6DD58C)
    /// The "decoy" row label: a muted red (as on Android).
    static let decoy = Color(light: 0xB3404A, dark: 0xFF8A95)
}

extension Color {
    /// A colour with one value for light mode and one for dark mode.
    init(light: UInt32, dark: UInt32) {
        func rgb(_ v: UInt32) -> (CGFloat, CGFloat, CGFloat) {
            (CGFloat((v >> 16) & 0xFF) / 255, CGFloat((v >> 8) & 0xFF) / 255, CGFloat(v & 0xFF) / 255)
        }
        let (lr, lg, lb) = rgb(light), (dr, dg, db) = rgb(dark)
        #if os(macOS)
        self.init(nsColor: NSColor(name: nil) { a in
            a.bestMatch(from: [.darkAqua, .vibrantDark, .accessibilityHighContrastDarkAqua]) != nil
                ? NSColor(srgbRed: dr, green: dg, blue: db, alpha: 1)
                : NSColor(srgbRed: lr, green: lg, blue: lb, alpha: 1)
        })
        #else
        self.init(uiColor: UIColor { t in
            t.userInterfaceStyle == .dark
                ? UIColor(red: dr, green: dg, blue: db, alpha: 1)
                : UIColor(red: lr, green: lg, blue: lb, alpha: 1)
        })
        #endif
    }
}

extension View {
    /// The whole app's look: gold tint on a warm background. No app-wide
    /// foreground style: it would turn every plain button's gold to black.
    /// Menus read from the top down: iOS otherwise turns one that opens
    /// upward over, with its first item at the bottom.
    func vultiTheme() -> some View {
        self.tint(Palette.primary)
            .menuOrder(.fixed)
            .background(Palette.surface.ignoresSafeArea())
    }

    /// A sheet that comes from a vault wears that vault's colour, whatever
    /// is in front (docs/APP-UI.md "Homes"): its tint and its background.
    func vultiTheme(_ c: HomeColour) -> some View {
        let t = Palette.tones(c)
        // The whole sheet too: its content can be shorter than the sheet.
        return self.tint(t.primary).background(t.surface.ignoresSafeArea()).presentationBackground(t.surface)
    }

    /// A toolbar button in gold. It keeps the system toolbar style, so the
    /// Mac spaces and sizes it to Apple's toolbar metrics.
    @ViewBuilder func vultiAction() -> some View {
        #if os(macOS)
        self.foregroundStyle(Palette.primary)
        #else
        self
        #endif
    }

    /// The same for a Menu in a toolbar.
    @ViewBuilder func vultiMenu() -> some View {
        #if os(macOS)
        self.menuIndicator(.hidden).foregroundStyle(Palette.primary).tint(Palette.primary)
        #else
        self
        #endif
    }

    /// An inline Delete in a Form, in red.
    @ViewBuilder func vultiDestructive() -> some View {
        #if os(macOS)
        self.buttonStyle(.press).foregroundStyle(Palette.error)
        #else
        self
        #endif
    }

    /// An inline text button in a Form, in gold.
    @ViewBuilder func vultiLink() -> some View {
        #if os(macOS)
        self.buttonStyle(.press).foregroundStyle(Palette.primary)
        #else
        self
        #endif
    }

    /// A List or Form on the app's background.
    func vultiList() -> some View {
        self.scrollContentBackground(.hidden).background(Palette.surface.ignoresSafeArea())
    }
}

/// Every full-size button on a page has this size, on every platform
/// (Android: ButtonWidth in ui/Screens.kt).
enum PageButton {
    static let width: CGFloat = 240
    static let height: CGFloat = 56
}

/// Two page buttons side by side where they fit (Mac, iPad), else one
/// under the other (iPhone: two at PageButton.width overflow the screen).
struct ButtonPair<Content: View>: View {
    @ViewBuilder let content: () -> Content
    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12, content: content)
            VStack(spacing: 12, content: content)
        }
    }
}

/// What every button does under the finger, so no tap is blind: it
/// shrinks a little and dims while held, and on iPhone a light tick
/// as it goes down.
extension View {
    @ViewBuilder func pressEffect(_ pressed: Bool, dim: Double = 0.55) -> some View {
        let shown = self.opacity(pressed ? dim : 1)
            .scaleEffect(pressed ? 0.95 : 1)
            .animation(.easeOut(duration: pressed ? 0.06 : 0.18), value: pressed)
        #if os(iOS)
        shown.sensoryFeedback(.impact(weight: .light, intensity: 0.7), trigger: pressed) { _, now in now }
        #else
        shown
        #endif
    }
}

/// A plain button (an icon, a word, a whole row) that still answers the
/// tap: in place of `.plain`, which gives no sign at all on the Mac.
struct PressStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.opacity(enabled ? 1 : 0.4).pressEffect(configuration.isPressed)
    }
}

extension ButtonStyle where Self == PressStyle {
    static var press: PressStyle { PressStyle() }
}

/// The filled, rounded primary button, as on Android.
struct PrimaryStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title3.weight(.semibold))
            // Longer in some languages: smaller letters before a cut.
            .lineLimit(1).minimumScaleFactor(0.65)
            .padding(.horizontal, 16)
            .frame(width: PageButton.width, height: PageButton.height)
            .foregroundStyle(Palette.onPrimary)
            .background(Palette.primary.opacity(enabled ? (configuration.isPressed ? 0.85 : 1) : 0.4), in: Capsule())
            .contentShape(Capsule())
            .pressEffect(configuration.isPressed, dim: 0.8)
    }
}

/// Get on the home screen: filled like Primary, as tall as the search field.
struct GetStyle: ButtonStyle {
    /// Get and the (+) under it share this width.
    static let width: CGFloat = 96
    static let height: CGFloat = 60
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title3.weight(.semibold))
            .padding(.horizontal, 26)
            .frame(minWidth: Self.width)
            .frame(height: Self.height)
            .foregroundStyle(Palette.onPrimary)
            .background(Palette.primary.opacity(enabled ? (configuration.isPressed ? 0.85 : 1) : 0.4), in: Capsule())
            .contentShape(Capsule())
            .pressEffect(configuration.isPressed, dim: 0.8)
    }
}

/// The outlined button beside or under a Primary, the same size. `filled`
/// puts it on a solid background, for use over the camera.
struct SecondaryStyle: ButtonStyle {
    var filled = false
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title3.weight(.medium))
            // Longer in some languages: smaller letters before a cut.
            .lineLimit(1).minimumScaleFactor(0.65)
            .padding(.horizontal, 16)
            .frame(width: PageButton.width, height: PageButton.height)
            .foregroundStyle(filled ? Palette.onSurface : Palette.primary)
            // A plain word unless filled (over the camera): an outline would
            // echo the rounded fields and clash with them.
            .background(filled ? Palette.surface : Color.clear, in: Capsule())
            .opacity(enabled ? 1 : 0.4)
            .contentShape(Capsule())
            .pressEffect(configuration.isPressed)
    }
}

/// The locked home's (+) under Get: Get's width, a plain gold sign (the
/// secondary look: no fill, no outline).
struct PlusStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title2.weight(.semibold))
            .foregroundStyle(Palette.onPrimary)
            // Filled like Get, so the grid doesn't show through it.
            // Get's size and shape.
            .frame(width: GetStyle.width, height: GetStyle.height)
            .background(Palette.primary.opacity(enabled ? (configuration.isPressed ? 0.85 : 1) : 0.4), in: Capsule())
            .contentShape(Capsule())
            .pressEffect(configuration.isPressed, dim: 0.8)
    }
}

/// A word in gold with no outline: the home screen's Unlock and Scan, so
/// they sit quietly under the search field instead of matching its shape.
struct WordStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title3.weight(.semibold))
            .lineLimit(1).minimumScaleFactor(0.65)
            .foregroundStyle(Palette.primary)
            .frame(minWidth: 120, minHeight: 44)
            .opacity(enabled ? 1 : 0.4)
            .contentShape(Rectangle())
            .pressEffect(configuration.isPressed)
    }
}

/// The big rounded entry field: Get's site search and the vault name.
struct CapsuleField: View {
    let icon: String
    let prompt: String
    @Binding var text: String
    var focused: FocusState<Bool>.Binding
    /// A vault name: typed as dots like a password, so nobody looking at
    /// the screen reads it. The eye shows it while it is held open.
    var secure = false
    @State private var reveal = false

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: icon)
                .font(.title3)
                .foregroundStyle(Palette.onSurfaceVariant)
            Group {
                if secure && !reveal { SecureField(prompt, text: $text) } else { TextField(prompt, text: $text) }
            }
            .textFieldStyle(.plain)
            .font(.title3)
            .plainEntry()
            .focused(focused)
            if secure {
                Button {
                    reveal.toggle()
                    // The field was swapped: keep typing in it.
                    DispatchQueue.main.async { focused.wrappedValue = true }
                } label: {
                    Image(systemName: reveal ? "eye.slash" : "eye")
                        .font(.title3)
                        .foregroundStyle(Palette.onSurfaceVariant)
                }
                .buttonStyle(.press)
                .accessibilityLabel(reveal ? tr("Hide") : tr("Show"))
            } else if !text.isEmpty {
                Button { text = "" } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.title3)
                        .foregroundStyle(Palette.onSurfaceVariant)
                }
                .buttonStyle(.press)
                .accessibilityLabel(tr("Clear"))
            }
        }
        .padding(.horizontal, 18)
        .frame(height: 60)
        .background(Palette.surfaceContainerHigh, in: Capsule())
        .overlay(Capsule().strokeBorder(focused.wrappedValue ? Palette.primary : Palette.outlineVariant,
                                        lineWidth: focused.wrappedValue ? 2 : 1))
        .contentShape(Capsule())
        .onTapGesture { focused.wrappedValue = true }
    }
}
