// What the phone lets the user feel: a scan read, devices paired, an
// unlock, a Get that found something, a save, a copy, a code arriving.
// Nothing on the Mac.
#if os(iOS)
import UIKit
#endif

enum Haptics {
    /// Done: unlocked, paired, found, saved, a code shown.
    @MainActor static func success() {
        #if os(iOS)
        UINotificationFeedbackGenerator().notificationOccurred(.success)
        #endif
    }

    /// Needs a look: nothing found, a device asks to join, a code to show.
    @MainActor static func warning() {
        #if os(iOS)
        UINotificationFeedbackGenerator().notificationOccurred(.warning)
        #endif
    }

    /// Did not work.
    @MainActor static func error() {
        #if os(iOS)
        UINotificationFeedbackGenerator().notificationOccurred(.error)
        #endif
    }

    /// A small step: copied, locked, one device joined.
    @MainActor static func tap() {
        #if os(iOS)
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        #endif
    }
}
