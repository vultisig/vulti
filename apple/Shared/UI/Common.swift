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
    var systemImage: String?
    let action: () -> Void
    init(_ title: String, systemImage: String? = nil, action: @escaping () -> Void) {
        self.title = title
        self.systemImage = systemImage
        self.action = action
    }
    var body: some View {
        Button(action: action) {
            Group {
                if let systemImage { Label(title, systemImage: systemImage) } else { Text(title) }
            }
        }
        .buttonStyle(PrimaryStyle())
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

struct QRImage: View {
    let text: String
    var body: some View {
        if let image = Self.render(text) {
            Image(decorative: image, scale: 1)
                .interpolation(.none)
                .resizable()
                .aspectRatio(1, contentMode: .fit)
                .padding(16)
                .background(Color.white) // a light quiet zone in dark mode too
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .frame(maxWidth: 360, maxHeight: 360)
                .accessibilityLabel("Vulti code")
        }
    }

    static func render(_ text: String) -> CGImage? {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(text.utf8)
        f.correctionLevel = "M"
        guard let out = f.outputImage else { return nil }
        return CIContext().createCGImage(out, from: out.extent)
    }
}

/// Green dot "Linked to <name>" or grey dot "Not linked", and "Synced <time>".
struct LinkStatus: View {
    let linkedTo: String?
    let lastSync: Date?
    var body: some View {
        VStack(spacing: 2) {
            HStack(spacing: 6) {
                Circle().fill(linkedTo == nil ? Color.gray : Color.green).frame(width: 8, height: 8)
                Text(linkedTo.map { "Linked to \($0)" } ?? "Not linked")
            }
            .font(.caption)
            if let lastSync {
                Text("Synced \(lastSync.formatted(date: .omitted, time: .shortened))")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
        }
        .accessibilityElement(children: .combine)
    }
}

/// A value with a Copy button; `secret` values are masked until revealed.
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
                        .buttonStyle(.borderless)
                        .foregroundStyle(Palette.primary)
                        .accessibilityLabel(reveal ? "Hide" : "Reveal")
                }
                Button("Copy") { Clipboard.copy(value, secret: secret) }
                    .buttonStyle(.borderless)
                    .foregroundStyle(Palette.primary)
            }
        }
    }
}

enum Clipboard {
    /// Copies `text`. Secrets leave the clipboard after 60 s where the
    /// platform allows it.
    @MainActor static func copy(_ text: String, secret: Bool) {
        #if os(macOS)
        let pb = NSPasteboard.general
        pb.clearContents()
        pb.setString(text, forType: .string)
        guard secret else { return }
        let count = pb.changeCount
        DispatchQueue.main.asyncAfter(deadline: .now() + 60) {
            if pb.changeCount == count { pb.clearContents() }
        }
        #else
        if secret {
            UIPasteboard.general.setItems([["public.utf8-plain-text": text]],
                                          options: [.expirationDate: Date().addingTimeInterval(60), .localOnly: true])
        } else {
            UIPasteboard.general.string = text
        }
        #endif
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
enum Palette {
    static let primary = Color(light: 0x7D581D, dark: 0xE9C088)
    static let onPrimary = Color(light: 0xFFF8F2, dark: 0x563B0F)
    static let primaryContainer = Color(light: 0xFFCC85, dark: 0x6A4D20)
    static let onPrimaryContainer = Color(light: 0x644206, dark: 0xFFDEB4)
    static let secondaryContainer = Color(light: 0xFADEBC, dark: 0x4A3820)
    static let onSecondaryContainer = Color(light: 0x624F34, dark: 0xD5BB9A)
    static let background = Color(light: 0xFFF8F4, dark: 0x120D08)
    static let surface = Color(light: 0xFFF8F4, dark: 0x120D08)
    static let onSurface = Color(light: 0x3A3125, dark: 0xF3E3D1)
    static let onSurfaceVariant = Color(light: 0x695D4F, dark: 0xB7A998)
    static let outline = Color(light: 0x85796A, dark: 0x807365)
    static let outlineVariant = Color(light: 0xBEB09F, dark: 0x514639)
    static let surfaceContainer = Color(light: 0xFAECDD, dark: 0x1F1810)
    static let surfaceContainerHigh = Color(light: 0xF5E6D6, dark: 0x261E15)
    static let surfaceContainerHighest = Color(light: 0xF0E0CE, dark: 0x2D2419)
    static let error = Color(light: 0xA73B21, dark: 0xF97758)
    static let errorContainer = Color(light: 0xFD795A, dark: 0x85230A)
    static let onErrorContainer = Color(light: 0x6E1400, dark: 0xFF9B82)
    /// Pending saves: the amber "needs a look" colour, as on Android.
    static let review = Color(light: 0x9A5B00, dark: 0xFFB951)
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
    func vultiTheme() -> some View {
        self.tint(Palette.primary)
            .background(Palette.surface.ignoresSafeArea())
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
        self.buttonStyle(.borderless).foregroundStyle(Palette.error)
        #else
        self
        #endif
    }

    /// An inline text button in a Form, in gold.
    @ViewBuilder func vultiLink() -> some View {
        #if os(macOS)
        self.buttonStyle(.borderless).foregroundStyle(Palette.primary)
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

/// The filled, rounded primary button, as on Android.
struct PrimaryStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title3.weight(.semibold))
            .lineLimit(1)
            .frame(width: PageButton.width, height: PageButton.height)
            .foregroundStyle(Palette.onPrimary)
            .background(Palette.primary.opacity(enabled ? (configuration.isPressed ? 0.85 : 1) : 0.4), in: Capsule())
            .contentShape(Capsule())
    }
}

/// Get on the home screen: filled like Primary, as tall as the search field.
struct GetStyle: ButtonStyle {
    /// Get and the (+) under it share this width.
    static let width: CGFloat = 96
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title3.weight(.semibold))
            .padding(.horizontal, 26)
            .frame(minWidth: Self.width)
            .frame(height: 60)
            .foregroundStyle(Palette.onPrimary)
            .background(Palette.primary.opacity(enabled ? (configuration.isPressed ? 0.85 : 1) : 0.4), in: Capsule())
            .contentShape(Capsule())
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
            .lineLimit(1)
            .frame(width: PageButton.width, height: PageButton.height)
            .foregroundStyle(filled ? Palette.onSurface : Palette.primary)
            // A plain word unless filled (over the camera): an outline would
            // echo the rounded fields and clash with them.
            .background(filled ? Palette.surface : Color.clear, in: Capsule())
            .opacity(enabled ? (configuration.isPressed ? 0.7 : 1) : 0.4)
            .contentShape(Capsule())
    }
}

/// A word in gold with no outline: the home screen's Unlock and Scan, so
/// they sit quietly under the search field instead of matching its shape.
/// The locked home's (+) under Get: Get's width, a plain gold sign (the
/// secondary look: no fill, no outline).
struct PlusStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title2.weight(.semibold))
            .frame(width: GetStyle.width, height: 44)
            .foregroundStyle(Palette.primary)
            .opacity(enabled ? (configuration.isPressed ? 0.5 : 1) : 0.4)
            .contentShape(Capsule())
    }
}

struct WordStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.title3.weight(.semibold))
            .lineLimit(1)
            .foregroundStyle(Palette.primary)
            .frame(minWidth: 120, minHeight: 44)
            .opacity(enabled ? (configuration.isPressed ? 0.5 : 1) : 0.4)
            .contentShape(Rectangle())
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
                .buttonStyle(.plain)
                .accessibilityLabel(reveal ? "Hide" : "Show")
            } else if !text.isEmpty {
                Button { text = "" } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.title3)
                        .foregroundStyle(Palette.onSurfaceVariant)
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Clear")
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
