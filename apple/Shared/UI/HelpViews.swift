// Help sheets: the (?) on a screen opens two or three simple pictures, one
// line each, then Got it. The pictures are drawn here in the app's gold
// (lines, no image files), so they stay sharp and follow light and dark.
// Gold carries the meaning; grey is off, lost or not involved. A dotted
// line is linked, a solid line is working together now.
// The same sheets, words and pictures are in Android's Help.kt.
import SwiftUI

enum HelpTopic: String, Identifiable {
    case howItWorks, unlocking, whileLocked, autofill, chrome, importing, newDevice, vault, decoy, sharing
    var id: String { rawValue }

    var title: String {
        switch self {
        case .howItWorks: tr("How Vulti works")
        case .unlocking: tr("Unlocking")
        case .whileLocked: tr("While locked")
        case .autofill: tr("Filling in browsers")
        case .chrome: tr("Vulti in Chrome, Edge, Brave, Arc and Firefox")
        case .importing: tr("Bringing passwords in")
        case .newDevice: tr("Replacing a device")
        case .vault: tr("Your vault")
        case .decoy: tr("The decoy vault")
        case .sharing: tr("Sharing")
        }
    }

    var panels: [HelpPanel] {
        switch self {
        case .howItWorks: [
            HelpPanel(tr("Your vault lives on 3 devices, or on 2 and an emergency key."), Draw.threeDevices),
            HelpPanel(tr("Any 2 pieces together unlock it. One alone can't, so a lost device is safe."), Draw.twoOfThree),
            HelpPanel(tr("To unlock, scan your other device's code, then {0}.", Bio.name), Draw.quickUnlock),
        ]
        case .unlocking: [
            HelpPanel(tr("Unlock, type your vault name, then {0}. A code appears.", Bio.name), Draw.unlockSteps),
            HelpPanel(tr("Scan it with another device. Changes sync while both are open."), Draw.linkedOpen),
        ]
        case .whileLocked: [
            HelpPanel(tr("Get finds a login without unlocking, with just {0}.", Bio.name), Draw.getLocked),
            HelpPanel(tr("Add saves now. It joins the vault at the next unlock."), Draw.addLocked),
        ]
        case .autofill: [
            HelpPanel(tr("Turn on Vulti in {0}. Once per device.", Self.autofillSettings), Draw.autofillSwitch),
            HelpPanel(tr("In a login field, pick Vulti. One match fills; similar sites ask first."), Draw.fillField),
        ]
        case .chrome: [
            HelpPanel(tr("In Settings, AutoFill, click your browser for its steps: nothing to download."), Draw.chromeAdd),
            HelpPanel(tr("On a login page, click it or press ⌘⇧L, then {0}.", Bio.name), Draw.chromeFill),
            HelpPanel(tr("After you sign in, it offers to save the login to Vulti."), Draw.chromeSave),
        ]
        case .importing: [
            HelpPanel(tr("In Passwords, choose Export to app, then Vulti. No file needed."), Draw.exportToApp),
            HelpPanel(tr("Or import a CSV export, then delete the file."), Draw.csvImport),
        ]
        case .newDevice: [
            HelpPanel(tr("Lost or replacing a device?"), Draw.lostDevice),
            HelpPanel(tr("Your other two devices, or one and your emergency key, bring in the new one."), Draw.bringIn),
            HelpPanel(tr("The old one's key piece stops working, even if it is found."), Draw.oldRevoked),
        ]
        case .vault: [
            HelpPanel(tr("Changes sync with your other device while both are open."), Draw.linkedOpen),
            HelpPanel(tr("Logins added while locked join the vault here."), Draw.addLocked),
        ]
        case .decoy: [
            HelpPanel(tr("Choose what the decoy shows with Add to decoy."), Draw.decoyRows),
            HelpPanel(tr("Any other vault name opens the decoy. It looks like a real vault."), Draw.decoyOpens),
            HelpPanel(Draw.decoyGetLine, Draw.decoyGet),
        ]
        case .sharing: [
            HelpPanel(tr("Choose what to share with Share, or by kind in Settings, under Sharing."), Draw.sharedRows),
            HelpPanel(Self.shareHow, Draw.shareScan),
            HelpPanel(tr("They can look up, update and add to what you share."), Draw.shareLimits),
        ]
        }
    }

    #if os(macOS)
    static var shareHow: String { tr("To add someone, click Show share code. They scan it with their device.") }
    #else
    static var shareHow: String { tr("To add someone, tap Show share code. They scan it with their device.") }
    #endif

    #if os(macOS)
    static var autofillSettings: String { tr("System Settings › General › AutoFill & Passwords") }
    #else
    static var autofillSettings: String { tr("Settings › General › AutoFill & Passwords") }
    #endif
}

struct HelpPanel {
    let caption: String
    let draw: (Sketch) -> Void
    init(_ caption: String, _ draw: @escaping (Sketch) -> Void) {
        self.caption = caption
        self.draw = draw
    }
}

/// This platform's word and symbol for the device-owner check.
enum Bio {
    #if os(macOS)
    static let name = "Touch ID"
    static let symbol = "touchid"
    #else
    static let name = "Face ID"
    static let symbol = "faceid"
    #endif
}

/// Got it on a help sheet hides that topic's (?) for good; a swipe down
/// (Esc on a Mac) only closes the sheet.
enum HelpDone {
    static func key(_ t: HelpTopic) -> String { "help.done.\(t.rawValue)" }
    static func set(_ t: HelpTopic) { UserDefaults.standard.set(true, forKey: key(t)) }
}

/// The (?) that opens a help sheet. Gone once its sheet's Got it is
/// pressed.
struct HelpButton: View {
    let topic: HelpTopic
    @State private var showing = false
    @AppStorage private var done: Bool

    init(topic: HelpTopic) {
        self.topic = topic
        _done = AppStorage(wrappedValue: false, HelpDone.key(topic))
    }

    var body: some View {
        if !done || showing { button }
    }

    private var button: some View {
        Button { showing = true } label: {
            Image(systemName: "questionmark.circle")
                .font(.title3)
                .foregroundStyle(Palette.primary)
                .frame(width: 32, height: 32)
                .contentShape(Rectangle())
        }
        .buttonStyle(.press)
        .accessibilityLabel(tr("Help: {0}", topic.title))
        .sheet(isPresented: $showing) { HelpSheet(topic: topic).vultiTheme() }
    }
}

/// Shows `topic` once per device by itself, then never again.
struct HelpOnce: ViewModifier {
    let topic: HelpTopic
    @State private var showing = false

    func body(content: Content) -> some View {
        content
            .task {
                guard !UserDefaults.standard.bool(forKey: key) else { return }
                UserDefaults.standard.set(true, forKey: key)
                showing = true
            }
            .sheet(isPresented: $showing) { HelpSheet(topic: topic).vultiTheme() }
    }

    private var key: String { "help.seen.\(topic.rawValue)" }
}

extension View {
    func helpOnce(_ topic: HelpTopic) -> some View { modifier(HelpOnce(topic: topic)) }
}

struct HelpSheet: View {
    let topic: HelpTopic
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(spacing: 18) {
                    Text(topic.title)
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(Palette.onSurface)
                        .padding(.top, 8)
                    ForEach(Array(topic.panels.enumerated()), id: \.offset) { _, p in
                        VStack(spacing: 8) {
                            HelpPicture(draw: p.draw)
                            Text(p.caption)
                                .font(.callout)
                                .foregroundStyle(Palette.onSurface)
                                .multilineTextAlignment(.center)
                                .fixedSize(horizontal: false, vertical: true)
                                .padding(.horizontal, 6)
                        }
                        .accessibilityElement(children: .combine)
                    }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 16)
            }
            Primary(tr("Got it")) {
                HelpDone.set(topic)
                dismiss()
            }
                .keyboardShortcut(.defaultAction)
                .padding(.vertical, 16)
            #if os(macOS)
            // Esc: close, keeping the (?).
            Button("") { dismiss() }.keyboardShortcut(.cancelAction).frame(width: 0, height: 0).opacity(0)
            #endif
        }
        .background(Palette.surface)
        #if os(macOS)
        .frame(width: 400, height: 560)
        #else
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        #endif
    }
}

/// One picture: drawn on a 320 x 150 grid, scaled to the sheet's width.
struct HelpPicture: View {
    let draw: (Sketch) -> Void
    var body: some View {
        Canvas { ctx, size in
            ctx.scaleBy(x: size.width / Sketch.width, y: size.height / Sketch.height)
            draw(Sketch(ctx: ctx))
        }
        .aspectRatio(Sketch.width / Sketch.height, contentMode: .fit)
        .background(Palette.surfaceContainer, in: RoundedRectangle(cornerRadius: 18))
        .accessibilityHidden(true)
    }
}

// MARK: - The drawing parts

/// The parts every picture reuses: Mac, phone, key piece, Vulti's shield,
/// fields, links. Coordinates are on the 320 x 150 grid.
struct Sketch {
    static let width: CGFloat = 320
    static let height: CGFloat = 150
    let ctx: GraphicsContext
    /// A vault's own colour (its logo, wherever it is drawn); nil: the app's now.
    var tones: Palette.Tones? = nil

    var gold: Color { tones?.primary ?? Palette.primary }
    var soft: Color { Palette.primaryContainer }
    var dim: Color { Palette.outlineVariant }
    var ink: Color { Palette.onSurface }
    var muted: Color { Palette.onSurfaceVariant }
    var paper: Color { Palette.surface }

    func line(_ p: Path, _ c: Color? = nil, width: CGFloat = 2.5, dash: [CGFloat] = []) {
        ctx.stroke(p, with: .color(c ?? gold),
                   style: StrokeStyle(lineWidth: width, lineCap: .round, lineJoin: .round, dash: dash))
    }

    func fill(_ p: Path, _ c: Color) { ctx.fill(p, with: .color(c)) }

    func rect(_ r: CGRect, radius: CGFloat, fill f: Color? = nil, stroke s: Color? = nil, width: CGFloat = 2.5) {
        let p = Path(roundedRect: r, cornerRadius: radius)
        if let f { fill(p, f) }
        if let s { line(p, s, width: width) }
    }

    func disc(_ c: CGPoint, _ r: CGFloat, _ color: Color) {
        fill(Path(ellipseIn: CGRect(x: c.x - r, y: c.y - r, width: 2 * r, height: 2 * r)), color)
    }

    func text(_ s: String, _ p: CGPoint, size: CGFloat = 11, color: Color? = nil,
              weight: Font.Weight = .regular, anchor: UnitPoint = .center) {
        ctx.draw(Text(s).font(.system(size: size, weight: weight)).foregroundColor(color ?? muted), at: p, anchor: anchor)
    }

    /// An SF Symbol fitted into `r`, in one colour.
    func symbol(_ name: String, _ r: CGRect, _ c: Color? = nil) {
        var img = ctx.resolve(Image(systemName: name).renderingMode(.template))
        img.shading = .color(c ?? gold)
        let s = img.size
        guard s.width > 0, s.height > 0 else { return }
        let k = min(r.width / s.width, r.height / s.height)
        let w = s.width * k, h = s.height * k
        ctx.draw(img, in: CGRect(x: r.midX - w / 2, y: r.midY - h / 2, width: w, height: h))
    }

    /// Dotted: linked. Solid: working together now.
    func link(_ a: CGPoint, _ b: CGPoint, solid: Bool = false) {
        var p = Path()
        p.move(to: a)
        p.addLine(to: b)
        if solid { line(p, width: 3) } else { line(p, width: 2, dash: [2, 6]) }
    }

    /// A dotted step arrow between two steps of a flow.
    func step(_ a: CGPoint, _ b: CGPoint) {
        link(a, b)
        var head = Path()
        head.move(to: CGPoint(x: b.x - 5, y: b.y - 5))
        head.addLine(to: b)
        head.addLine(to: CGPoint(x: b.x - 5, y: b.y + 5))
        line(head, width: 2)
    }

    /// A Mac in the box `r` (drawn as 110 x 80). Returns its screen.
    @discardableResult func mac(_ r: CGRect, on: Bool = true) -> CGRect {
        let k = r.width / 110, c = on ? gold : dim
        let screen = CGRect(x: r.minX + 7 * k, y: r.minY + 3 * k, width: 96 * k, height: 62 * k)
        rect(screen, radius: 7 * k, fill: paper, stroke: c)
        var base = Path()
        base.move(to: CGPoint(x: r.minX + 2 * k, y: r.minY + 72 * k))
        base.addLine(to: CGPoint(x: r.minX + 108 * k, y: r.minY + 72 * k))
        base.addLine(to: CGPoint(x: r.minX + 102 * k, y: r.minY + 78 * k))
        base.addLine(to: CGPoint(x: r.minX + 8 * k, y: r.minY + 78 * k))
        base.closeSubpath()
        line(base, c)
        return screen
    }

    /// A phone in the box `r` (drawn as 48 x 84). Returns its screen.
    @discardableResult func phone(_ r: CGRect, on: Bool = true, fill f: Color? = nil) -> CGRect {
        let k = r.width / 48, c = on ? gold : dim
        let body = CGRect(x: r.minX + 2 * k, y: r.minY + 2 * k, width: 44 * k, height: 80 * k)
        rect(body, radius: 10 * k, fill: f ?? paper, stroke: c)
        var notch = Path()
        notch.move(to: CGPoint(x: r.minX + 18 * k, y: r.minY + 9 * k))
        notch.addLine(to: CGPoint(x: r.minX + 30 * k, y: r.minY + 9 * k))
        line(notch, c)
        return body.insetBy(dx: 6 * k, dy: 14 * k)
    }

    /// A key piece, 30 x 16, its left edge at `x`, centred on `y`.
    func key(_ x: CGFloat, _ y: CGFloat, on: Bool = true, broken: Bool = false) {
        let c = on ? gold : dim
        let ring = Path(ellipseIn: CGRect(x: x + 2, y: y - 6, width: 12, height: 12))
        if on { fill(ring, soft) }
        line(ring, c)
        var p = Path()
        p.move(to: CGPoint(x: x + 14, y: y))
        p.addLine(to: CGPoint(x: x + 27, y: y))
        p.move(to: CGPoint(x: x + 23, y: y))
        p.addLine(to: CGPoint(x: x + 23, y: y + 5))
        p.move(to: CGPoint(x: x + 27, y: y))
        p.addLine(to: CGPoint(x: x + 27, y: y + 4))
        line(p, c)
        if broken {
            var slash = Path()
            slash.move(to: CGPoint(x: x + 16, y: y - 8))
            slash.addLine(to: CGPoint(x: x + 22, y: y + 9))
            line(slash, Palette.error, width: 2.5)
        }
    }

    /// Vulti's mark: the shield with a keyhole, in the square `r`.
    func shield(_ r: CGRect) {
        let k = r.width / 100
        func pt(_ x: CGFloat, _ y: CGFloat) -> CGPoint { CGPoint(x: r.minX + x * k, y: r.minY + y * k) }
        var s = Path()
        s.move(to: pt(50, 10))
        s.addLine(to: pt(84, 22))
        s.addLine(to: pt(84, 46))
        s.addCurve(to: pt(50, 92), control1: pt(84, 68), control2: pt(70, 84))
        s.addCurve(to: pt(16, 46), control1: pt(30, 84), control2: pt(16, 68))
        s.addLine(to: pt(16, 22))
        s.closeSubpath()
        fill(s, gold)
        disc(pt(50, 48), 8 * k, paper)
        var stem = Path()
        stem.move(to: pt(46, 52))
        stem.addLine(to: pt(54, 52))
        stem.addLine(to: pt(56.5, 68))
        stem.addLine(to: pt(43.5, 68))
        stem.closeSubpath()
        fill(stem, paper)
    }

    /// A small QR code, `size` square, at `o`.
    func qr(_ o: CGPoint, _ size: CGFloat) {
        let k = size / 46
        func box(_ x: CGFloat, _ y: CGFloat, _ w: CGFloat, _ h: CGFloat, _ c: Color) {
            fill(Path(CGRect(x: o.x + x * k, y: o.y + y * k, width: w * k, height: h * k)), c)
        }
        for (x, y) in [(0.0, 0.0), (32.0, 0.0), (0.0, 32.0)] {
            fill(Path(roundedRect: CGRect(x: o.x + x * k, y: o.y + y * k, width: 14 * k, height: 14 * k), cornerRadius: 2 * k), gold)
            box(x + 4, y + 4, 6, 6, paper)
        }
        for (x, y, w, h) in [(19.0, 2.0, 6.0, 6.0), (19, 13, 9, 6), (32, 20, 6, 9), (20, 25, 6, 6),
                             (40, 34, 6, 12), (20, 38, 12, 6)] {
            box(x, y, w, h, gold)
        }
    }

    /// A text field; `placeholder` shows `value` greyed, as a prompt.
    func field(_ r: CGRect, _ value: String, icon: String? = nil, placeholder: Bool = false) {
        rect(r, radius: r.height / 2, fill: paper, stroke: gold, width: 2)
        var x = r.minX + 12
        if let icon {
            symbol(icon, CGRect(x: x, y: r.midY - 6, width: 12, height: 12), muted)
            x += 17
        }
        text(value, CGPoint(x: x, y: r.midY), size: 11, color: placeholder ? muted : ink, anchor: .leading)
    }

    /// The owner check (Face ID / Touch ID) on a soft disc.
    func bio(_ c: CGPoint, _ r: CGFloat = 24, symbol name: String = Bio.symbol) {
        disc(c, r, soft)
        symbol(name, CGRect(x: c.x - r * 0.62, y: c.y - r * 0.62, width: r * 1.24, height: r * 1.24))
    }

    /// List rows on a screen: a short gold bar over a longer grey one each.
    func rows(_ r: CGRect, count: Int, tags: Set<Int> = [], tag: String = tr("decoy"), tagColor: Color = Palette.decoy) {
        let h = r.height / CGFloat(count)
        for i in 0..<count {
            let y = r.minY + CGFloat(i) * h + h / 2
            fill(Path(roundedRect: CGRect(x: r.minX, y: y - 5, width: r.width * 0.42, height: 4), cornerRadius: 2), ink.opacity(0.7))
            fill(Path(roundedRect: CGRect(x: r.minX, y: y + 2, width: r.width * 0.6, height: 3), cornerRadius: 1.5), dim)
            if tags.contains(i) {
                let w: CGFloat = tag.count > 5 ? 34 : 30
                let t = CGRect(x: r.maxX - w, y: y - 6, width: w, height: 12)
                rect(t, radius: 6, fill: tagColor.opacity(0.18))
                text(tag, CGPoint(x: t.midX, y: t.midY), size: 7.5, color: tagColor, weight: .semibold)
            }
            if i < count - 1 {
                var d = Path()
                d.move(to: CGPoint(x: r.minX, y: r.minY + CGFloat(i + 1) * h))
                d.addLine(to: CGPoint(x: r.maxX, y: r.minY + CGFloat(i + 1) * h))
                line(d, dim, width: 0.75)
            }
        }
    }

    /// A switch, 38 x 20, at `o`.
    func toggle(_ o: CGPoint, on: Bool) {
        let r = CGRect(x: o.x, y: o.y, width: 38, height: 20)
        rect(r, radius: 10, fill: on ? gold : dim.opacity(0.6))
        disc(CGPoint(x: on ? r.maxX - 10 : r.minX + 10, y: r.midY), 8, paper)
    }

    /// Small grey labels under the steps of a flow.
    func labels(_ items: [(String, CGFloat)], y: CGFloat = 132) {
        for (s, x) in items { text(s, CGPoint(x: x, y: y), size: 10.5) }
    }
}

// MARK: - The pictures

enum Draw {
    // 1. How Vulti works

    static func threeDevices(_ s: Sketch) {
        s.link(CGPoint(x: 84, y: 96), CGPoint(x: 120, y: 80))
        s.link(CGPoint(x: 236, y: 96), CGPoint(x: 200, y: 80))
        s.mac(CGRect(x: 105, y: 14, width: 110, height: 80))
        s.phone(CGRect(x: 34, y: 56, width: 48, height: 84))
        s.phone(CGRect(x: 238, y: 56, width: 48, height: 84))
        s.key(145, 46)
        s.key(43, 102)
        s.key(247, 102)
    }

    static func twoOfThree(_ s: Sketch) {
        s.link(CGPoint(x: 84, y: 88), CGPoint(x: 112, y: 66), solid: true)
        s.mac(CGRect(x: 105, y: 14, width: 110, height: 80))
        s.phone(CGRect(x: 34, y: 56, width: 48, height: 84))
        s.phone(CGRect(x: 238, y: 56, width: 48, height: 84), on: false)
        s.key(145, 46)
        s.key(43, 102)
        s.key(247, 102, on: false)
        s.disc(CGPoint(x: 104, y: 116), 15, s.soft)
        s.symbol("lock.open.fill", CGRect(x: 94, y: 106, width: 20, height: 20))
        s.symbol("lock.fill", CGRect(x: 292, y: 118, width: 16, height: 18), s.dim)
    }

    /// The quick unlock: the Mac shows its code, a phone scans it, Face ID, open.
    static func quickUnlock(_ s: Sketch) {
        let screen = s.mac(CGRect(x: 10, y: 26, width: 118, height: 86))
        s.qr(CGPoint(x: screen.midX - 21, y: screen.midY - 21), 42)
        s.step(CGPoint(x: 132, y: 66), CGPoint(x: 154, y: 66))
        let ps = s.phone(CGRect(x: 160, y: 22, width: 50, height: 88))
        // scan frame and line on the phone
        var f = Path()
        let a = ps.insetBy(dx: 2, dy: 8)
        for (p, dx, dy) in [(CGPoint(x: a.minX, y: a.minY), 1.0, 1.0), (CGPoint(x: a.maxX, y: a.minY), -1.0, 1.0),
                            (CGPoint(x: a.maxX, y: a.maxY), -1.0, -1.0), (CGPoint(x: a.minX, y: a.maxY), 1.0, -1.0)] {
            f.move(to: CGPoint(x: p.x, y: p.y + 7 * dy))
            f.addLine(to: p)
            f.addLine(to: CGPoint(x: p.x + 7 * dx, y: p.y))
        }
        s.line(f, width: 2)
        var scanLine = Path()
        scanLine.move(to: CGPoint(x: a.minX + 3, y: a.midY))
        scanLine.addLine(to: CGPoint(x: a.maxX - 3, y: a.midY))
        s.line(scanLine, width: 2.5)
        s.step(CGPoint(x: 216, y: 66), CGPoint(x: 236, y: 66))
        // The phone checks its owner, whichever device this sheet is on.
        s.bio(CGPoint(x: 264, y: 66), 22, symbol: "faceid")
        s.disc(CGPoint(x: 296, y: 98), 12, s.gold)
        s.symbol("lock.open.fill", CGRect(x: 289, y: 91, width: 14, height: 14), s.paper)
        s.labels([(tr("One shows"), 69), (tr("Other scans"), 185), ("Face ID", 264)], y: 134)
    }

    // 2. Unlocking

    static func unlockSteps(_ s: Sketch) {
        s.field(CGRect(x: 12, y: 56, width: 108, height: 30), "••••••••", icon: "key")
        s.step(CGPoint(x: 126, y: 71), CGPoint(x: 148, y: 71))
        s.bio(CGPoint(x: 178, y: 71))
        s.step(CGPoint(x: 208, y: 71), CGPoint(x: 230, y: 71))
        s.rect(CGRect(x: 238, y: 36, width: 70, height: 70), radius: 10, fill: s.paper)
        s.qr(CGPoint(x: 250, y: 48), 46)
        s.labels([(tr("Vault name"), 66), (Bio.name, 178), (tr("Code"), 273)], y: 128)
    }

    static func linkedOpen(_ s: Sketch) {
        s.link(CGPoint(x: 156, y: 70), CGPoint(x: 204, y: 70), solid: true)
        let m = s.mac(CGRect(x: 30, y: 20, width: 124, height: 90))
        s.rows(m.insetBy(dx: 12, dy: 10), count: 3)
        let p = s.phone(CGRect(x: 214, y: 20, width: 52, height: 91))
        s.rows(p.insetBy(dx: 1, dy: 4), count: 3)
        let pill = CGRect(x: 128, y: 124, width: 64, height: 18)
        s.rect(pill, radius: 9, fill: s.paper)
        s.disc(CGPoint(x: pill.minX + 11, y: pill.midY), 3.5, .green)
        s.text(tr("Linked"), CGPoint(x: pill.minX + 19, y: pill.midY), size: 10, color: s.ink, anchor: .leading)
    }

    // 3. While locked

    static func getLocked(_ s: Sketch) {
        s.field(CGRect(x: 12, y: 56, width: 104, height: 30), "northbank", icon: "magnifyingglass")
        s.step(CGPoint(x: 122, y: 71), CGPoint(x: 144, y: 71))
        s.bio(CGPoint(x: 174, y: 71))
        s.step(CGPoint(x: 202, y: 71), CGPoint(x: 220, y: 71))
        let card = CGRect(x: 226, y: 38, width: 88, height: 66)
        s.rect(card, radius: 10, fill: s.paper, stroke: s.gold, width: 2)
        s.text("northbank.com.au", CGPoint(x: card.minX + 8, y: card.minY + 14), size: 8, color: s.gold,
               weight: .semibold, anchor: .leading)
        s.text("aj@mail", CGPoint(x: card.minX + 8, y: card.minY + 32), size: 9.5, color: s.ink, anchor: .leading)
        for i in 0..<6 { s.disc(CGPoint(x: card.minX + 11 + CGFloat(i) * 8, y: card.minY + 50), 2.5, s.gold) }
        s.labels([(tr("Get"), 64), (Bio.name, 174), (tr("Found"), 270)], y: 128)
    }

    static func addLocked(_ s: Sketch) {
        s.disc(CGPoint(x: 56, y: 70), 24, s.gold)
        s.symbol("plus", CGRect(x: 44, y: 58, width: 24, height: 24), s.paper)
        s.step(CGPoint(x: 90, y: 70), CGPoint(x: 126, y: 70))
        s.disc(CGPoint(x: 160, y: 70), 24, s.soft)
        s.symbol("clock", CGRect(x: 146, y: 56, width: 28, height: 28))
        s.step(CGPoint(x: 194, y: 70), CGPoint(x: 230, y: 70))
        s.shield(CGRect(x: 236, y: 38, width: 64, height: 64))
        s.labels([(tr("Add"), 56), (tr("Waits, safe"), 160), (tr("Next unlock"), 268)], y: 124)
    }

    // 4. Filling in browsers

    static func autofillSwitch(_ s: Sketch) {
        s.rect(CGRect(x: 30, y: 18, width: 260, height: 114), radius: 14, fill: s.paper)
        s.text(tr("AUTOFILL FROM"), CGPoint(x: 48, y: 38), size: 10, color: s.muted, weight: .semibold, anchor: .leading)
        s.rect(CGRect(x: 48, y: 54, width: 22, height: 22), radius: 6, fill: s.dim.opacity(0.7))
        s.rect(CGRect(x: 80, y: 61, width: 70, height: 8), radius: 4, fill: s.dim.opacity(0.7))
        s.toggle(CGPoint(x: 232, y: 55), on: false)
        var d = Path()
        d.move(to: CGPoint(x: 48, y: 88))
        d.addLine(to: CGPoint(x: 270, y: 88))
        s.line(d, s.dim, width: 1)
        s.shield(CGRect(x: 44, y: 95, width: 30, height: 30))
        s.text("Vulti", CGPoint(x: 80, y: 110), size: 14, color: s.ink, weight: .semibold, anchor: .leading)
        s.toggle(CGPoint(x: 232, y: 100), on: true)
    }

    static func fillField(_ s: Sketch) {
        s.rect(CGRect(x: 14, y: 38, width: 104, height: 26), radius: 7, fill: s.paper, stroke: s.gold, width: 2)
        s.text(tr("Username"), CGPoint(x: 24, y: 51), size: 11, anchor: .leading)
        s.rect(CGRect(x: 14, y: 70, width: 104, height: 34), radius: 9, fill: s.paper, stroke: s.gold, width: 1.5)
        s.shield(CGRect(x: 20, y: 74, width: 26, height: 26))
        s.text("Vulti", CGPoint(x: 50, y: 87), size: 12, color: s.ink, weight: .semibold, anchor: .leading)
        s.step(CGPoint(x: 126, y: 76), CGPoint(x: 148, y: 76))
        s.bio(CGPoint(x: 178, y: 76), 26)
        s.step(CGPoint(x: 210, y: 76), CGPoint(x: 228, y: 76))
        s.rect(CGRect(x: 234, y: 50, width: 76, height: 22), radius: 6, fill: s.paper, stroke: s.gold, width: 2)
        s.text("aj@mail", CGPoint(x: 242, y: 61), size: 10, color: s.ink, anchor: .leading)
        s.rect(CGRect(x: 234, y: 80, width: 76, height: 22), radius: 6, fill: s.paper, stroke: s.gold, width: 2)
        for i in 0..<5 { s.disc(CGPoint(x: 246 + CGFloat(i) * 10, y: 91), 3, s.gold) }
        s.labels([(tr("Tap the field"), 66), (Bio.name, 178), (tr("Filled"), 272)], y: 130)
    }

    // 4b. Vulti in Chrome (Mac)

    /// A browser window in `r` with `host` in the address bar; returns the page area.
    private static func browser(_ s: Sketch, _ r: CGRect, host: String, button on: Bool) -> CGRect {
        s.rect(r, radius: 10, fill: s.paper, stroke: s.dim, width: 2)
        for i in 0..<3 { s.disc(CGPoint(x: r.minX + 12 + CGFloat(i) * 9, y: r.minY + 12), 2.6, s.dim) }
        s.rect(CGRect(x: r.minX + 42, y: r.minY + 5, width: r.width - 82, height: 15), radius: 7.5, fill: s.dim.opacity(0.35))
        s.text(host, CGPoint(x: r.minX + 52, y: r.minY + 12.5), size: 9.5, color: s.muted, anchor: .leading)
        s.shield(CGRect(x: r.maxX - 32, y: r.minY + 3, width: 19, height: 19))
        if on { s.rect(CGRect(x: r.maxX - 35, y: r.minY + 1, width: 25, height: 23), radius: 6, stroke: s.gold, width: 1.5) }
        var d = Path()
        d.move(to: CGPoint(x: r.minX, y: r.minY + 26))
        d.addLine(to: CGPoint(x: r.maxX, y: r.minY + 26))
        s.line(d, s.dim, width: 1)
        return CGRect(x: r.minX, y: r.minY + 26, width: r.width, height: r.height - 26)
    }

    static func chromeAdd(_ s: Sketch) {
        let page = browser(s, CGRect(x: 40, y: 18, width: 240, height: 106), host: "chrome://extensions", button: true)
        s.rect(CGRect(x: page.minX + 20, y: page.minY + 18, width: 200, height: 40), radius: 9, fill: s.paper, stroke: s.gold, width: 2)
        s.shield(CGRect(x: page.minX + 30, y: page.minY + 24, width: 28, height: 28))
        s.text("Vulti", CGPoint(x: page.minX + 66, y: page.minY + 38), size: 13, color: s.ink, weight: .semibold, anchor: .leading)
        s.toggle(CGPoint(x: page.minX + 176, y: page.minY + 27), on: true)
    }

    static func chromeFill(_ s: Sketch) {
        let page = browser(s, CGRect(x: 10, y: 22, width: 150, height: 96), host: "bank.com", button: true)
        s.rect(CGRect(x: page.minX + 16, y: page.minY + 12, width: 118, height: 18), radius: 5, fill: s.paper, stroke: s.gold, width: 1.5)
        s.text("aj@mail", CGPoint(x: page.minX + 24, y: page.minY + 21), size: 9.5, color: s.ink, anchor: .leading)
        s.rect(CGRect(x: page.minX + 16, y: page.minY + 38, width: 118, height: 18), radius: 5, fill: s.paper, stroke: s.gold, width: 1.5)
        for i in 0..<6 { s.disc(CGPoint(x: page.minX + 28 + CGFloat(i) * 9, y: page.minY + 47), 2.6, s.gold) }
        s.step(CGPoint(x: 168, y: 70), CGPoint(x: 196, y: 70))
        s.bio(CGPoint(x: 228, y: 70), 26)
        s.text("⌘⇧L", CGPoint(x: 182, y: 56), size: 10, color: s.gold, weight: .semibold)
        s.labels([(tr("Click or ⌘⇧L"), 85), (Bio.name, 228)], y: 136)
    }

    static func chromeSave(_ s: Sketch) {
        let page = browser(s, CGRect(x: 30, y: 18, width: 260, height: 110), host: "bank.com", button: true)
        let pop = CGRect(x: page.maxX - 150, y: page.minY + 6, width: 140, height: 70)
        s.rect(pop, radius: 9, fill: s.paper, stroke: s.gold, width: 2)
        s.text(tr("Save this login?"), CGPoint(x: pop.minX + 12, y: pop.minY + 16), size: 10.5, color: s.ink, weight: .semibold, anchor: .leading)
        s.text("aj@mail", CGPoint(x: pop.minX + 12, y: pop.minY + 34), size: 10, color: s.muted, anchor: .leading)
        s.rect(CGRect(x: pop.maxX - 56, y: pop.minY + 44, width: 46, height: 18), radius: 6, fill: s.gold)
        s.text(tr("Save"), CGPoint(x: pop.maxX - 33, y: pop.minY + 53), size: 10, color: s.paper, weight: .semibold)
        s.rect(CGRect(x: page.minX + 16, y: page.minY + 20, width: 70, height: 14), radius: 4, fill: s.dim.opacity(0.5))
        s.rect(CGRect(x: page.minX + 16, y: page.minY + 42, width: 70, height: 14), radius: 4, fill: s.dim.opacity(0.5))
    }

    // 5. Bringing passwords in

    static func exportToApp(_ s: Sketch) {
        let tile = CGRect(x: 40, y: 34, width: 64, height: 64)
        s.rect(tile, radius: 16, fill: s.paper, stroke: s.dim, width: 2)
        s.symbol("key.fill", tile.insetBy(dx: 16, dy: 16), s.muted)
        s.step(CGPoint(x: 116, y: 66), CGPoint(x: 204, y: 66))
        s.text(tr("Export to app"), CGPoint(x: 160, y: 52), size: 10.5, color: s.gold, weight: .semibold)
        s.shield(CGRect(x: 212, y: 30, width: 72, height: 72))
        s.labels([(tr("Passwords"), 72), ("Vulti", 248)], y: 124)
    }

    static func csvImport(_ s: Sketch) {
        let doc = CGRect(x: 36, y: 34, width: 52, height: 64)
        var p = Path()
        p.move(to: CGPoint(x: doc.minX + 6, y: doc.minY))
        p.addLine(to: CGPoint(x: doc.maxX - 14, y: doc.minY))
        p.addLine(to: CGPoint(x: doc.maxX, y: doc.minY + 14))
        p.addLine(to: CGPoint(x: doc.maxX, y: doc.maxY - 6))
        p.addQuadCurve(to: CGPoint(x: doc.maxX - 6, y: doc.maxY), control: CGPoint(x: doc.maxX, y: doc.maxY))
        p.addLine(to: CGPoint(x: doc.minX + 6, y: doc.maxY))
        p.addQuadCurve(to: CGPoint(x: doc.minX, y: doc.maxY - 6), control: CGPoint(x: doc.minX, y: doc.maxY))
        p.addLine(to: CGPoint(x: doc.minX, y: doc.minY + 6))
        p.addQuadCurve(to: CGPoint(x: doc.minX + 6, y: doc.minY), control: CGPoint(x: doc.minX, y: doc.minY))
        s.fill(p, s.paper)
        s.line(p, s.gold, width: 2)
        s.text("CSV", CGPoint(x: doc.midX, y: doc.midY + 6), size: 12, color: s.gold, weight: .bold)
        s.step(CGPoint(x: 98, y: 66), CGPoint(x: 126, y: 66))
        s.shield(CGRect(x: 130, y: 34, width: 64, height: 64))
        s.step(CGPoint(x: 202, y: 66), CGPoint(x: 230, y: 66))
        s.disc(CGPoint(x: 264, y: 66), 26, s.soft)
        s.symbol("trash", CGRect(x: 250, y: 52, width: 28, height: 28))
        s.labels([(tr("Export file"), 62), (tr("Import"), 162), (tr("Delete it"), 264)], y: 124)
    }

    // 6. Replacing a device

    static func lostDevice(_ s: Sketch) {
        s.mac(CGRect(x: 44, y: 30, width: 100, height: 73))
        s.phone(CGRect(x: 160, y: 40, width: 44, height: 77))
        s.phone(CGRect(x: 236, y: 40, width: 44, height: 77), on: false)
        s.disc(CGPoint(x: 258, y: 78), 13, Palette.error.opacity(0.15))
        s.symbol("xmark", CGRect(x: 251, y: 71, width: 14, height: 14), Palette.error)
        s.text("?", CGPoint(x: 290, y: 38), size: 22, color: s.muted, weight: .semibold)
    }

    static func bringIn(_ s: Sketch) {
        s.link(CGPoint(x: 134, y: 74), CGPoint(x: 150, y: 74), solid: true)
        s.mac(CGRect(x: 18, y: 32, width: 112, height: 82))
        s.phone(CGRect(x: 154, y: 32, width: 46, height: 81))
        s.key(58, 62)
        s.key(162, 76)
        s.step(CGPoint(x: 208, y: 74), CGPoint(x: 236, y: 74))
        s.phone(CGRect(x: 244, y: 32, width: 46, height: 81), fill: s.soft)
        s.key(252, 76)
        s.text("new", CGPoint(x: 267, y: 126), size: 10.5, color: s.gold, weight: .semibold)
    }

    static func oldRevoked(_ s: Sketch) {
        s.phone(CGRect(x: 60, y: 30, width: 50, height: 88), on: false)
        s.key(70, 76, on: false, broken: true)
        s.step(CGPoint(x: 126, y: 74), CGPoint(x: 176, y: 74))
        s.symbol("lock.fill", CGRect(x: 192, y: 52, width: 40, height: 44), s.gold)
        s.labels([(tr("Old device"), 85), (tr("Locked out"), 212)], y: 134)
    }

    // 7. The decoy vault

    static func decoyRows(_ s: Sketch) {
        let card = CGRect(x: 50, y: 18, width: 220, height: 114)
        s.rect(card, radius: 14, fill: s.paper)
        s.rows(card.insetBy(dx: 16, dy: 10), count: 4, tags: [1, 3])
    }

    static func decoyOpens(_ s: Sketch) {
        s.field(CGRect(x: 12, y: 56, width: 120, height: 30), tr("Other name"), icon: "key", placeholder: true)
        s.step(CGPoint(x: 140, y: 71), CGPoint(x: 164, y: 71))
        let p = s.phone(CGRect(x: 176, y: 20, width: 56, height: 98))
        s.rows(p.insetBy(dx: 1, dy: 4), count: 3)
        s.text(tr("looks real"), CGPoint(x: 272, y: 71), size: 10.5, color: s.muted)
    }

    /// Get held while locked: only what the decoy shows.
    static var decoyGetLine: String { tr("Hold Get while locked to find only what the decoy shows.") }

    static func decoyGet(_ s: Sketch) {
        let button = CGRect(x: 24, y: 52, width: 72, height: 38)
        s.rect(button, radius: 19, fill: s.gold)
        s.text(tr("Get"), CGPoint(x: button.midX, y: button.midY), size: 13, color: s.paper, weight: .semibold)
        s.text(tr("hold"), CGPoint(x: 116, y: 71), size: 11, color: s.gold, weight: .semibold)
        s.step(CGPoint(x: 134, y: 71), CGPoint(x: 158, y: 71))
        let card = CGRect(x: 168, y: 28, width: 136, height: 86)
        s.rect(card, radius: 12, fill: s.paper)
        s.rows(card.insetBy(dx: 12, dy: 10), count: 2, tags: [0, 1])
    }

    // 8. Sharing

    static func sharedRows(_ s: Sketch) {
        let card = CGRect(x: 50, y: 18, width: 220, height: 114)
        s.rect(card, radius: 14, fill: s.paper)
        s.rows(card.insetBy(dx: 16, dy: 10), count: 4, tags: [0, 2], tag: tr("shared"), tagColor: Palette.shared)
    }

    /// Look up, update and add: yes. Unlock and the rest of the vault: no.
    static func shareLimits(_ s: Sketch) {
        for (x, name) in [(40.0, "magnifyingglass"), (100.0, "pencil"), (160.0, "plus")] {
            s.disc(CGPoint(x: x, y: 62), 22, s.soft)
            s.symbol(name, CGRect(x: x - 11, y: 51, width: 22, height: 22))
        }
        for (x, name) in [(224.0, "lock.open"), (284.0, "eye")] {
            s.disc(CGPoint(x: x, y: 62), 22, s.dim.opacity(0.35))
            s.symbol(name, CGRect(x: x - 11, y: 51, width: 22, height: 22), s.dim)
            var slash = Path()
            slash.move(to: CGPoint(x: x - 15, y: 77))
            slash.addLine(to: CGPoint(x: x + 15, y: 47))
            s.line(slash, Palette.error, width: 2.5)
        }
        s.labels([(tr("Look up"), 40), (tr("Update"), 100), (tr("Add"), 160), (tr("Unlock"), 224), (tr("The rest"), 284)], y: 112)
    }

    /// Show share code; they scan it; shared.
    static func shareScan(_ s: Sketch) {
        s.rect(CGRect(x: 22, y: 30, width: 72, height: 72), radius: 12, fill: s.paper)
        s.qr(CGPoint(x: 35, y: 43), 46)
        s.step(CGPoint(x: 104, y: 66), CGPoint(x: 130, y: 66))
        let p = s.phone(CGRect(x: 138, y: 20, width: 50, height: 88))
        s.symbol("qrcode.viewfinder", p.insetBy(dx: 3, dy: 12))
        s.step(CGPoint(x: 198, y: 66), CGPoint(x: 224, y: 66))
        s.disc(CGPoint(x: 262, y: 66), 24, s.gold)
        s.symbol("checkmark", CGRect(x: 250, y: 54, width: 24, height: 24), s.paper)
        s.labels([(tr("Show share code"), 58), (tr("They scan"), 163), (tr("Shared"), 262)], y: 134)
    }
}

/// Vulti's logo, the gold shield with its keyhole, filling its frame.
struct VultiMark: View {
    /// A vault's logo in its home's colour; nil: the colour of the home in front.
    var colour: HomeColour? = nil

    var body: some View {
        Canvas { ctx, size in
            let side = min(size.width, size.height)
            Sketch(ctx: ctx, tones: colour.map(Palette.tones)).shield(CGRect(x: (size.width - side) / 2, y: (size.height - side) / 2, width: side, height: side))
        }
        .accessibilityHidden(true)
    }
}

/// The top of the home screen: the logo, the name and what Vulti is for,
/// with How Vulti works beside it. Got it on that help: its (?) is gone,
/// and so is the line beside it.
/// The logo is the vault's card (docs/APP-UI.md "Homes"): it is drawn in
/// the colour of the home in front.
struct Brand: View {
    @AppStorage(HelpDone.key(.howItWorks)) private var helpDone = false
    /// While the two homes' logos slide past each other, `HomeLogos` draws both.
    var logoHidden = false
    /// The logo's size: it is the page's title (no name under it).
    static let logo: CGFloat = 128

    var body: some View {
        VStack(spacing: 14) {
            VultiMark().frame(width: Brand.logo, height: Brand.logo).opacity(logoHidden ? 0 : 1)
                .accessibilityLabel("Vulti").accessibilityAddTraits(.isHeader)
            if !helpDone {
            HStack(spacing: 2) {
                Text(tr("A private vault for passwords, files and 2FA codes"))
                    .font(.subheadline).foregroundStyle(Palette.onSurfaceVariant).multilineTextAlignment(.center)
                HelpButton(topic: .howItWorks)
            }
            }
        }
    }
}

// MARK: Docs, Privacy, Terms (docs/APP-UI.md Settings "About")

/// The site's help, privacy and terms pages as data (https://vulti.org/help.json,
/// made by scripts/build-help.py), downloaded when one is opened and drawn here.
struct HelpDoc: Decodable {
    struct Docs: Decodable { let title: String; let intro: String; let topics: [Topic] }
    struct Topic: Decodable, Identifiable, Hashable {
        let id: String, group: String, title: String, desc: String
        let use: [Block]
        let image: Picture?
        let tech: [Block]
    }
    struct Picture: Decodable, Hashable { let light: String; let dark: String; let alt: String }
    struct Page: Decodable { let title: String; let intro: [String]; let updated: String; let note: String?; let body: [Block] }
    enum Block: Decodable, Hashable {
        case heading(String), para(String), bullets([String], ordered: Bool), table(head: [String], rows: [[String]]), unknown
        private enum K: String, CodingKey { case h, p, ul, ol, table }
        private struct T: Decodable { let head: [String]; let rows: [[String]] }
        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: K.self)
            if let s = try c.decodeIfPresent(String.self, forKey: .h) { self = .heading(s) }
            else if let s = try c.decodeIfPresent(String.self, forKey: .p) { self = .para(s) }
            else if let l = try c.decodeIfPresent([String].self, forKey: .ul) { self = .bullets(l, ordered: false) }
            else if let l = try c.decodeIfPresent([String].self, forKey: .ol) { self = .bullets(l, ordered: true) }
            else if let t = try c.decodeIfPresent(T.self, forKey: .table) { self = .table(head: t.head, rows: t.rows) }
            else { self = .unknown } // a newer kind of block: left out
        }
    }
    let v: Int
    let docs: Docs
    let privacy: Page
    let terms: Page

    static let base = URL(string: "https://vulti.org/")!
    static let file = URL(string: "https://vulti.org/help.json")!
    static let docsPage = URL(string: "https://vulti.org/docs.html")!

    /// A page's picture: only one on the site, whatever address the file gives.
    static func picture(_ path: String) -> URL? {
        guard let url = URL(string: path, relativeTo: base)?.absoluteURL,
              url.scheme == base.scheme, url.host == base.host, url.port == nil, url.user == nil else { return nil }
        return url
    }

    /// The topics under their group names, in order.
    var groups: [(name: String, topics: [Topic])] {
        var out: [(name: String, topics: [Topic])] = []
        for t in docs.topics {
            if out.last?.name == t.group { out[out.count - 1].topics.append(t) } else { out.append((t.group, [t])) }
        }
        return out
    }
}

/// The last copy is kept, so the pages open at once and offline; a newer
/// one replaces it in the background.
@MainActor
final class HelpStore: ObservableObject {
    static let shared = HelpStore()
    @Published private(set) var doc: HelpDoc?
    @Published private(set) var failed = false
    private var loading = false

    private var cacheURL: URL? {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first?.appendingPathComponent("help.json")
    }

    func load() async {
        if doc == nil, let u = cacheURL, let d = try? Data(contentsOf: u) { doc = Self.decode(d) }
        guard !loading else { return }
        loading = true
        failed = false
        defer { loading = false }
        // No cookies or cache of the system's: only the request for the file.
        let session = URLSession(configuration: .ephemeral)
        var req = URLRequest(url: HelpDoc.file, timeoutInterval: 15)
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        do {
            let (data, resp) = try await session.data(for: req)
            guard (resp as? HTTPURLResponse)?.statusCode == 200, data.count < 2_000_000,
                  let fresh = Self.decode(data) else { throw URLError(.cannotParseResponse) }
            doc = fresh
            if let u = cacheURL { try? data.write(to: u, options: .atomic) }
        } catch {
            if doc == nil { failed = true }
        }
    }

    private static func decode(_ d: Data) -> HelpDoc? {
        guard let doc = try? JSONDecoder().decode(HelpDoc.self, from: d), doc.v == 1 else { return nil }
        return doc
    }
}

enum HelpPageKind: Hashable { case privacy, terms }

/// Where a link in the pages goes: "#topic", "privacy", "terms", or the browser.
private enum HelpLink: Hashable, Identifiable {
    case topic(HelpDoc.Topic), page(HelpPageKind)
    var id: Self { self }
}

/// Settings, About: Docs, Privacy, Terms and the version.
struct AboutSection: View {
    var body: some View {
        Section(tr("About")) {
            NavigationLink { HelpDocsView().vultiTheme() } label: { Label(tr("Docs"), systemImage: "book") }
            NavigationLink { HelpPageView(kind: .privacy).vultiTheme() } label: { Label(tr("Privacy"), systemImage: "hand.raised") }
            NavigationLink { HelpPageView(kind: .terms).vultiTheme() } label: { Label(tr("Terms"), systemImage: "doc.text") }
            LabeledContent { Text(Self.version).textSelection(.enabled) } label: { Label(tr("Version"), systemImage: "info.circle") }
        }
    }

    static var version: String {
        let i = Bundle.main.infoDictionary
        return "\(i?["CFBundleShortVersionString"] as? String ?? "?") (\(i?["CFBundleVersion"] as? String ?? "?"))"
    }
}

/// Docs: the topics under their groups.
struct HelpDocsView: View {
    @ObservedObject private var store = HelpStore.shared

    var body: some View {
        HelpLoading(store: store) { doc in
            List { Group {
                Section {
                    Text(doc.docs.intro).font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                        .listRowBackground(Color.clear)
                }
                ForEach(doc.groups, id: \.name) { g in
                    Section(g.name) {
                        ForEach(g.topics) { t in
                            NavigationLink { HelpTopicView(topic: t).vultiTheme() } label: { Text(t.title) }
                        }
                    }
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }
            .vultiList()
        }
        .navigationTitle(tr("Docs"))
    }
}

/// One topic: what it is, how to use it, the screenshot, and how it works (folded).
struct HelpTopicView: View {
    let topic: HelpDoc.Topic
    @State private var techOpen = false
    @State private var link: HelpLink?
    @ObservedObject private var store = HelpStore.shared
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(topic.title).font(.title.weight(.semibold)).foregroundStyle(Palette.onSurface)
                HelpText(topic.desc).font(.title3).foregroundStyle(Palette.onSurfaceVariant)
                Text(tr("How to use")).font(.headline).foregroundStyle(Palette.onSurface).padding(.top, 6)
                HelpBlocks(blocks: topic.use)
                if let p = topic.image, let url = HelpDoc.picture(scheme == .dark ? p.dark : p.light) {
                    // The site's screenshot; no room taken if it can't be fetched.
                    AsyncImage(url: url) { phase in
                        switch phase {
                        case .success(let img):
                            img.resizable().scaledToFit()
                                .clipShape(RoundedRectangle(cornerRadius: 22, style: .continuous))
                                .overlay(RoundedRectangle(cornerRadius: 22, style: .continuous).stroke(Palette.outlineVariant, lineWidth: 1))
                        case .empty:
                            Color.clear.aspectRatio(690.0 / 1500.0, contentMode: .fit)
                        default:
                            EmptyView()
                        }
                    }
                        .frame(maxWidth: 280)
                        .frame(maxWidth: .infinity)
                        .accessibilityLabel(p.alt)
                        .padding(.vertical, 6)
                }
                DisclosureGroup(isExpanded: $techOpen) {
                    HelpBlocks(blocks: topic.tech).padding(.top, 8)
                } label: {
                    Text(tr("How it works")).font(.headline).foregroundStyle(Palette.onSurface)
                }
                .padding(.top, 6)
            }
            .frame(maxWidth: 640, alignment: .leading)
            .padding(20)
            .frame(maxWidth: .infinity)
        }
        .helpLinks(store: store, link: $link)
        .navigationTitle(topic.title)
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
    }
}

/// Privacy or Terms.
struct HelpPageView: View {
    let kind: HelpPageKind
    @State private var link: HelpLink?
    @ObservedObject private var store = HelpStore.shared

    var body: some View {
        HelpLoading(store: store) { doc in
            let page = kind == .privacy ? doc.privacy : doc.terms
            ScrollView {
                VStack(alignment: .leading, spacing: 14) {
                    ForEach(Array(page.intro.enumerated()), id: \.offset) { _, s in
                        HelpText(s).font(.title3).foregroundStyle(Palette.onSurface)
                    }
                    if !page.updated.isEmpty { Text(page.updated).font(.footnote).foregroundStyle(Palette.onSurfaceVariant) }
                    if let note = page.note {
                        HelpText(note).font(.callout).foregroundStyle(Palette.onSurface)
                            .padding(12)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(Palette.primaryContainer.opacity(0.5), in: RoundedRectangle(cornerRadius: 12))
                    }
                    HelpBlocks(blocks: page.body)
                }
                .frame(maxWidth: 640, alignment: .leading)
                .padding(20)
                .frame(maxWidth: .infinity)
            }
            .helpLinks(store: store, link: $link)
        }
        .navigationTitle(kind == .privacy ? tr("Privacy") : tr("Terms"))
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
    }
}

/// The page once there is a copy; a spinner while the first one comes;
/// "Couldn't load" with Try again and Open in browser.
private struct HelpLoading<Content: View>: View {
    @ObservedObject var store: HelpStore
    @ViewBuilder let content: (HelpDoc) -> Content
    @Environment(\.openURL) private var openURL

    var body: some View {
        Group {
            if let doc = store.doc {
                content(doc)
            } else if store.failed {
                VStack(spacing: 16) {
                    Image(systemName: "wifi.exclamationmark").font(.system(size: 40)).foregroundStyle(Palette.onSurfaceVariant)
                    Text(tr("Couldn't load. Check the connection.")).foregroundStyle(Palette.onSurface)
                    Button(tr("Try again")) { Task { await store.load() } }.buttonStyle(.borderedProminent)
                    Button(tr("Open in browser")) { openURL(HelpDoc.docsPage) }
                }
                .padding(24)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .task { await store.load() }
    }
}

/// The page's blocks: headings, paragraphs, lists, and the table as one card per row.
private struct HelpBlocks: View {
    let blocks: [HelpDoc.Block]

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            ForEach(Array(blocks.enumerated()), id: \.offset) { _, b in
                switch b {
                case .heading(let s):
                    HelpText(s).font(.headline).foregroundStyle(Palette.onSurface).padding(.top, 8)
                case .para(let s):
                    HelpText(s).foregroundStyle(Palette.onSurface)
                case .bullets(let items, let ordered):
                    VStack(alignment: .leading, spacing: 8) {
                        ForEach(Array(items.enumerated()), id: \.offset) { i, s in
                            HStack(alignment: .firstTextBaseline, spacing: 8) {
                                Text(ordered ? "\(i + 1)." : "•").monospacedDigit()
                                    .foregroundStyle(Palette.primary)
                                    .frame(minWidth: 18, alignment: .trailing)
                                HelpText(s).foregroundStyle(Palette.onSurface)
                            }
                        }
                    }
                case .table(let head, let rows):
                    VStack(spacing: 8) {
                        ForEach(Array(rows.enumerated()), id: \.offset) { _, row in
                            VStack(alignment: .leading, spacing: 4) {
                                if let first = row.first { HelpText(first).font(.subheadline.weight(.semibold)) }
                                ForEach(1..<max(row.count, 1), id: \.self) { i in
                                    HStack(alignment: .firstTextBaseline) {
                                        Text(i < head.count ? head[i] : "").foregroundStyle(Palette.onSurfaceVariant)
                                        Spacer()
                                        HelpText(row[i])
                                    }
                                    .font(.subheadline)
                                }
                            }
                            .foregroundStyle(Palette.onSurface)
                            .padding(12)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 12))
                        }
                    }
                case .unknown:
                    EmptyView()
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

/// A line of the pages: **bold**, `code` and [links](target).
private struct HelpText: View {
    let s: String
    init(_ s: String) { self.s = s }

    var body: some View {
        Text(Self.attributed(s)).fixedSize(horizontal: false, vertical: true)
    }

    static func attributed(_ s: String) -> AttributedString {
        let opts = AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        return (try? AttributedString(markdown: s, options: opts)) ?? AttributedString(s)
    }
}

private extension View {
    /// Links in the pages: another topic or page opens here, the rest in the browser.
    func helpLinks(store: HelpStore, link: Binding<HelpLink?>) -> some View {
        environment(\.openURL, OpenURLAction { url in
            let s = url.absoluteString
            if s.hasPrefix("#"), let t = store.doc?.docs.topics.first(where: { $0.id == String(s.dropFirst()) }) {
                link.wrappedValue = .topic(t)
                return .handled
            }
            if s == "privacy" { link.wrappedValue = .page(.privacy); return .handled }
            if s == "terms" { link.wrappedValue = .page(.terms); return .handled }
            return url.scheme == "https" ? .systemAction : .discarded
        })
        .navigationDestination(item: link) { l in
            switch l {
            case .topic(let t): HelpTopicView(topic: t).vultiTheme()
            case .page(let k): HelpPageView(kind: k).vultiTheme()
            }
        }
    }
}
