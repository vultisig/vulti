// A vault's colour outside the app (docs/APP-UI.md "Homes"): the AutoFill
// sheets and the share sheet are tinted with the active vault's.
import SwiftUI

extension HomeColour {
    /// The colour itself and what is drawn on it, each for light and dark:
    /// the app's `Palette` has the same values as its accent.
    var accent: (fill: (light: UInt32, dark: UInt32), on: (light: UInt32, dark: UInt32)) {
        switch self {
        case .gold: return ((0x7D581D, 0xE9C088), (0xFFF8F2, 0x563B0F))
        case .teal: return ((0x206967, 0x69D8D4), (0xE9FDFD, 0x124846))
        case .blue: return ((0x2A5FA5, 0xADC9EE), (0xF6FAFF, 0x174075))
        case .violet: return ((0x753EC9, 0xD2BEF0), (0xFBF8FF, 0x512297))
        case .magenta: return ((0xA13183, 0xECB7DE), (0xFEF7FC, 0x711D5B))
        case .red: return ((0xA93830, 0xEEBAB7), (0xFFF8F7, 0x78211B))
        case .green: return ((0x246C33, 0x80DA92), (0xEEFDF1, 0x154A1F))
        case .grey: return ((0x5C5F66, 0xC5C7CB), (0xF9F9FA, 0x3E4045))
        }
    }

    private static func rgb(_ v: UInt32) -> (Double, Double, Double) {
        (Double((v >> 16) & 0xFF) / 255, Double((v >> 8) & 0xFF) / 255, Double(v & 0xFF) / 255)
    }

    private static func colour(_ v: (light: UInt32, dark: UInt32), _ scheme: ColorScheme) -> Color {
        let c = rgb(scheme == .dark ? v.dark : v.light)
        return Color(red: c.0, green: c.1, blue: c.2)
    }

    func fill(_ scheme: ColorScheme) -> Color { Self.colour(accent.fill, scheme) }
    func onFill(_ scheme: ColorScheme) -> Color { Self.colour(accent.on, scheme) }
}

/// A sheet outside the app wears the active vault's colour.
private struct ActiveTint: ViewModifier {
    let colour: HomeColour?
    @Environment(\.colorScheme) private var scheme
    func body(content: Content) -> some View {
        if let colour {
            content.tint(colour.fill(scheme)).environment(\.caution, colour == .gold ? .orange : colour.fill(scheme))
        } else { content }
    }
}

private struct CautionKey: EnvironmentKey { static let defaultValue: Color = .orange }

extension EnvironmentValues {
    /// A warning's colour: orange, but the vault's own colour in a vault that is not
    /// gold, where orange would read as the gold vault's.
    var caution: Color {
        get { self[CautionKey.self] }
        set { self[CautionKey.self] = newValue }
    }
}

private struct CautionStyle: ViewModifier {
    @Environment(\.caution) private var caution
    func body(content: Content) -> some View { content.foregroundStyle(caution) }
}

extension View {
    /// A warning's text, in `caution`.
    func cautionStyle() -> some View { modifier(CautionStyle()) }

    /// Tinted with the active vault's colour; nil: as it is.
    func activeTint(_ colour: HomeColour?) -> some View { modifier(ActiveTint(colour: colour)) }
}
