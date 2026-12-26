// Homes on the locked home (docs/APP-UI.md "Homes"): the logo is the vault
// in front, in its colour; beside it a (+) while the device has one vault,
// or the other vault's logo, smaller, at the right, with its Inbox
// number. And the colour picker. "Home" is never said to the user.
import SwiftUI

/// The logo with what two homes add to it.
struct HomeLogos: View {
    @ObservedObject var model: AppModel
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var adding = false
    /// The slide to the other home: both logos drawn here while it lasts
    /// (`sliding`), and where they are in it (`slid`: at its end).
    @State private var sliding = false
    @State private var slid = false
    private static let slide = 0.3

    /// The logo's size in `Brand`, and the other home's: half, all of it
    /// showing, 75% across the page on the logo's centre line.
    private let logo: CGFloat = Brand.logo
    private var small: CGFloat { logo / 2 }
    /// Where the other logo's centre rests in a window `w` wide: 75% across,
    /// and never so near that the two shields (about two thirds of their
    /// frames) touch.
    private func rest(_ w: CGFloat) -> CGFloat {
        max(w * 0.75, w / 2 + (logo + small) * 0.34 + 8)
    }

    var body: some View {
        Brand(logoHidden: sliding)
            .frame(maxWidth: .infinity)
            // Out to the window's edges (the home's padding is 16; taken back
            // below), so the other vault's logo is inside this view and all
            // of what shows of it takes a tap.
            .padding(.horizontal, 16)
            // The slide: the logo in front goes to the right at half size,
            // the other one comes to the middle at full size.
            .overlay(alignment: .top) {
                if sliding, let other = model.otherHome {
                    GeometryReader { g in
                        // From the middle to where the other vault's logo rests.
                        let d = rest(g.size.width) - g.size.width / 2
                        ZStack {
                            VultiMark(colour: model.homeColour)
                                .frame(width: logo, height: logo)
                                .scaleEffect(slid ? small / logo : 1)
                                .offset(x: slid ? d : 0)
                            VultiMark(colour: other.colour)
                                .frame(width: logo, height: logo)
                                .scaleEffect(slid ? 1 : small / logo)
                                .offset(x: slid ? 0 : d)
                        }
                        .frame(width: g.size.width, height: logo)
                    }
                    .frame(height: logo)
                    .allowsHitTesting(false)
                }
            }
            // One home: a small (+) to the right of the logo, on its centre line.
            .overlay(alignment: .top) {
                if model.canAddHome {
                    Button { adding = true } label: {
                        Image(systemName: "plus")
                            .font(.system(size: 13, weight: .semibold))
                            .frame(width: 28, height: 28)
                            .overlay(Circle().stroke(Palette.outlineVariant, lineWidth: 1))
                            .contentShape(Circle())
                    }
                    .buttonStyle(.press)
                    .foregroundStyle(Palette.onSurfaceVariant)
                    .offset(x: logo / 2 + 30, y: (logo - 28) / 2)
                    .accessibilityLabel(tr("Add another vault"))
                    .accessibilityIdentifier("addAnotherVault")
                }
            }
            // Two homes: the other one's logo, smaller, at the right, on the same line.
            .overlay(alignment: .top) {
                if let other = model.otherHome, !sliding {
                    GeometryReader { g in
                    Button { switchHome() } label: {
                        VultiMark(colour: other.colour)
                            .frame(width: small, height: small)
                            .overlay(alignment: .topLeading) {
                                if other.inbox > 0 {
                                    Text(other.inbox > 99 ? "99+" : "\(other.inbox)")
                                        .font(.caption2.weight(.bold))
                                        .monospacedDigit()
                                        .foregroundStyle(Palette.tones(other.colour).onPrimary)
                                        .padding(.horizontal, 5)
                                        .padding(.vertical, 1)
                                        .background(Capsule().fill(Palette.tones(other.colour).primary))
                                        .overlay(Capsule().stroke(Palette.surface, lineWidth: 1.5))
                                        .offset(x: -6, y: -4)
                                }
                            }
                    }
                    .buttonStyle(.press)
                    .offset(x: rest(g.size.width) - small / 2, y: (logo - small) / 2)
                    .accessibilityLabel(other.inbox > 0 ? tr("Your other vault, {0} in its Inbox", other.inbox) : tr("Your other vault"))
                    .accessibilityIdentifier("otherVault")
                    }
                    .frame(height: logo)
                }
            }
            .contentShape(Rectangle())
            // A swipe from the right across the logos brings the other to the front.
            .gesture(DragGesture(minimumDistance: 24).onEnded { g in
                if model.otherHome != nil, g.translation.width < -40, abs(g.translation.height) < 60 { switchHome() }
            })
            .alert(tr("Add another vault"), isPresented: $adding) {
                Button(tr("Add vault")) { model.addAnotherVault(scan: false) }
                Button(tr("Scan")) { model.addAnotherVault(scan: true) }
                Button(tr("Cancel"), role: .cancel) {}
            } message: {
                Text(tr("Keep a second vault on this device, apart from this one."))
            }
            .padding(.horizontal, -16)
    }

    /// The two slide past each other (0.3 s; no motion with Reduce Motion),
    /// then everything on the home becomes the other home's.
    private func switchHome() {
        guard !sliding, model.otherHome != nil else { return }
        guard !reduceMotion else { model.showOtherHome(); return }
        sliding = true
        slid = false
        Task { @MainActor in
            // Drawn once where they are, then moved.
            await Task.yield()
            withAnimation(.easeInOut(duration: Self.slide)) { slid = true }
            try? await Task.sleep(nanoseconds: UInt64(Self.slide * 1_000_000_000))
            model.showOtherHome()
            // The home is drawn again for the other vault; if it was not (nothing to show), back as it was.
            sliding = false
            slid = false
        }
    }
}

/// Every request another device, member or bot makes of this one: centred,
/// a headline in the vault's colour, who or what under it, the choices if
/// there are any, then [RequestMain] with [RequestQuiet] under it.
struct RequestSheet<Content: View, Buttons: View>: View {
    @ObservedObject var model: AppModel
    /// The colour of the vault asked about, whatever is in front.
    let colour: HomeColour
    let title: String
    var detail = ""
    /// Quieter lines under the detail.
    var notes: [String] = []
    /// A line to compare character by character (a key's fingerprint), in a monospaced font.
    var code = ""
    @ViewBuilder var content: () -> Content
    @ViewBuilder var buttons: () -> Buttons
    #if !os(macOS)
    @State private var height: CGFloat = 0
    #endif

    var body: some View {
        #if os(macOS)
        parts.frame(width: 400)
        #else
        // As tall as what it holds; with large text or a small phone it scrolls, so no button is cut off.
        ScrollView {
            parts.onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
        }
        .scrollBounceBehavior(.basedOnSize)
        .presentationDetents([height > 0 ? .height(height) : .medium])
        #endif
    }

    private var parts: some View {
        VStack(spacing: 28) {
            RequestHeader(colour: colour, logo: model.twoHomes, title: title, detail: detail, notes: notes, code: code)
            VStack(spacing: 20) {
                content()
                VStack(spacing: 8) { buttons() }
            }
        }
        .padding(.horizontal, 32)
        .padding(.top, 36)
        .padding(.bottom, 20)
        .frame(maxWidth: .infinity)
    }
}

/// Text with sites, usernames or a key's fingerprint in it. When one is too long
/// for its line the system breaks it with a hyphen that isn't in it, so it reads
/// as another one. Here it breaks between any two characters, with nothing
/// added; what is spoken is the plain text.
struct ExactText: View {
    let text: String
    init(_ text: String) { self.text = text }

    var body: some View { Text(Self.breakable(text)).accessibilityLabel(text) }

    /// A zero-width space between the characters of each long word that is a site, a username or a fingerprint.
    static func breakable(_ s: String) -> String {
        s.split(separator: " ", omittingEmptySubsequences: false).map { w in
            w.count > 12 && w.contains(where: { ".@:_/".contains($0) }) ? w.map(String.init).joined(separator: "\u{200B}") : String(w)
        }.joined(separator: " ")
    }
}

/// The top of a request: the headline (with two vaults, its vault's logo above it) and the lines under it.
struct RequestHeader: View {
    let colour: HomeColour
    var logo = false
    let title: String
    var detail = ""
    var notes: [String] = []
    var code = ""

    var body: some View {
        let t = Palette.tones(colour)
        VStack(spacing: 6) {
            if logo { VultiMark(colour: colour).frame(width: 28, height: 28).padding(.bottom, 4) }
            ExactText(title).font(.title2.weight(.semibold)).foregroundStyle(t.primary)
            if !detail.isEmpty { ExactText(detail).font(.headline).foregroundStyle(t.onSurfaceVariant) }
            ForEach(notes, id: \.self) { Text($0).font(.callout).foregroundStyle(t.onSurfaceVariant) }
            if !code.isEmpty {
                ExactText(code).font(.caption.monospaced()).foregroundStyle(t.onSurfaceVariant)
                    #if os(macOS)
                    .lineLimit(1).minimumScaleFactor(0.8)
                    #endif
            }
        }
        .multilineTextAlignment(.center)
        .fixedSize(horizontal: false, vertical: true)
    }
}

/// A request's yes: filled, as wide as the sheet.
struct RequestMain: View {
    let title: String
    let colour: HomeColour
    let action: () -> Void
    init(_ title: String, colour: HomeColour, action: @escaping () -> Void) { self.title = title; self.colour = colour; self.action = action }
    var body: some View {
        Button(action: action) {
            // The colour's own text on it: the system's white can't be read on dark mode's light gold.
            Text(title).fontWeight(.semibold).foregroundStyle(Palette.tones(colour).onPrimary).frame(maxWidth: .infinity)
        }
        #if os(macOS)
        .buttonStyle(RequestMainStyle(colour: colour))
        #else
        .buttonStyle(.borderedProminent)
        .controlSize(.large)
        #endif
    }
}

#if os(macOS)
/// The Mac's own prominent button turns grey while another app is in front,
/// which is when most requests come. This one keeps its colour.
private struct RequestMainStyle: ButtonStyle {
    let colour: HomeColour
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .frame(minHeight: 32)
            .background(Palette.tones(colour).primary, in: Capsule())
            .opacity(enabled ? 1 : 0.4)
            .contentShape(Capsule())
            .pressEffect(configuration.isPressed, dim: 0.8)
    }
}
#endif

/// A request's other answers: a word, as wide as [RequestMain] above it.
struct RequestQuiet: View {
    let title: String
    let colour: HomeColour
    let action: () -> Void
    init(_ title: String, colour: HomeColour, action: @escaping () -> Void) { self.title = title; self.colour = colour; self.action = action }
    #if os(macOS)
    private static let height: CGFloat = 32
    #else
    private static let height: CGFloat = 44
    #endif
    var body: some View {
        Button(action: action) {
            Text(title).font(.body.weight(.medium)).foregroundStyle(Palette.tones(colour).primary)
                .frame(maxWidth: .infinity, minHeight: Self.height)
                .contentShape(Rectangle())
        }
        .buttonStyle(.press)
    }
}

/// "For" and its times, as wide as the sheet. The Mac's own segmented
/// picker is only as wide as its words, so the Mac draws its own.
struct RequestTimes: View {
    let colour: HomeColour
    let choices: [Int]
    @Binding var minutes: Int
    let name: (Int) -> String

    var body: some View {
        let t = Palette.tones(colour)
        VStack(spacing: 8) {
            Text(tr("For||how long")).font(.callout).foregroundStyle(t.onSurfaceVariant)
            #if os(macOS)
            HStack(spacing: 0) {
                ForEach(choices, id: \.self) { m in
                    let on = minutes == m
                    Button { minutes = m } label: {
                        Text(name(m)).font(.body.weight(on ? .semibold : .regular))
                            .lineLimit(1).minimumScaleFactor(0.65)
                            .padding(.horizontal, 6)
                            .frame(maxWidth: .infinity, minHeight: 28)
                            .foregroundStyle(on ? t.onPrimary : t.onSurface)
                            .background(on ? t.primary : .clear, in: RoundedRectangle(cornerRadius: 7))
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.press)
                    .accessibilityAddTraits(on ? .isSelected : [])
                }
            }
            .padding(3)
            .background(t.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 10))
            .accessibilityElement(children: .contain)
            .accessibilityLabel(tr("For||how long"))
            #else
            Picker(tr("For||how long"), selection: $minutes) {
                ForEach(choices, id: \.self) { Text(name($0)).tag($0) }
            }
            .labelsHidden()
            .pickerStyle(.segmented)
            #endif
        }
    }
}

/// "Pick a colour for this vault": the eight as round swatches, with the
/// logo drawn in the chosen one above them; the other vault's colour is
/// greyed, "In use".
struct ColourPicker: View {
    @ObservedObject var model: AppModel
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 22) {
            VultiMark(colour: model.homeColour).frame(width: 72, height: 72)
            Text(tr("Pick a colour for this vault")).font(.title3.weight(.semibold)).foregroundStyle(Palette.onSurface)
            LazyVGrid(columns: Array(repeating: GridItem(.fixed(56), spacing: 14), count: 4), spacing: 14) {
                ForEach(HomeColour.allCases, id: \.self) { c in
                    let taken = model.colourInUse == c
                    Button { model.setColour(c) } label: {
                        VStack(spacing: 4) {
                            Circle().fill(Palette.tones(c).primary)
                                .frame(width: 40, height: 40)
                                .overlay(Circle().stroke(Palette.onSurface, lineWidth: model.homeColour == c ? 2.5 : 0).padding(-4))
                                .opacity(taken ? 0.3 : 1)
                            Text(taken ? tr("In use") : " ").font(.caption2).foregroundStyle(Palette.onSurfaceVariant)
                        }
                    }
                    .buttonStyle(.press)
                    .disabled(taken)
                    .accessibilityLabel(taken ? tr("{0}, in use", c.name) : c.name)
                    .accessibilityAddTraits(model.homeColour == c ? .isSelected : [])
                }
            }
            Button(tr("Done")) { dismiss() }.buttonStyle(GetStyle())
        }
        .padding(28)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        // The sheet follows the colour picked in it.
        .id(model.homeColour)
        .vultiTheme()
        #if os(macOS)
        .frame(width: 360, height: 400)
        #endif
    }
}
