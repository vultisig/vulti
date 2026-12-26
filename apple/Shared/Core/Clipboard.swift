// Copying to the clipboard, the same in the app and the share sheet's
// Vulti action.
#if os(macOS)
import AppKit
#else
import UIKit
#endif

enum Clipboard {
    /// Copies `text`. Secrets leave the clipboard after 60 s where the
    /// platform allows it.
    @MainActor static func copy(_ text: String, secret: Bool) {
        Haptics.tap()
        #if os(macOS)
        put(text, secret: secret, on: .general)
        guard secret else { return }
        let count = NSPasteboard.general.changeCount
        held = count
        DispatchQueue.main.asyncAfter(deadline: .now() + 60) {
            MainActor.assumeIsolated { if held == count { clearSecret() } }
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

    #if os(macOS)
    /// A secret stays on this Mac (no Universal Clipboard), and is marked as
    /// one, so clipboard managers that follow nspasteboard.org keep no copy.
    static func put(_ text: String, secret: Bool, on pb: NSPasteboard) {
        if secret { pb.prepareForNewContents(with: .currentHostOnly) } else { pb.clearContents() }
        pb.setString(text, forType: .string)
        if secret { pb.setString("", forType: concealed) }
    }

    static let concealed = NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")

    /// The clipboard's change count at the last secret copied, until it is cleared.
    @MainActor private static var held: Int?

    /// The last secret copied, off the clipboard if it is still there: after
    /// 60 s, or when the app quits before that.
    @MainActor static func clearSecret() {
        if held == NSPasteboard.general.changeCount { NSPasteboard.general.clearContents() }
        held = nil
    }
    #endif
}
