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
                Text(tr("Keep a second vault on this device, apart from this one. Each has its own code, decoy and inbox."))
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

/// The first line of a sheet that comes from a vault (docs/APP-UI.md
/// "Homes"): with two vaults on this device, that vault's logo, small,
/// before it.
struct AskFirstLine<Line: View>: View {
    @ObservedObject var model: AppModel
    let colour: HomeColour
    @ViewBuilder var line: () -> Line

    var body: some View {
        if model.twoHomes {
            HStack(alignment: .center, spacing: 8) {
                VultiMark(colour: colour).frame(width: 22, height: 22)
                line()
            }
        } else {
            line()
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
