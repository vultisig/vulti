// Copying to the clipboard, the same in the app and the share sheet's
// Vulti action.
#if os(macOS)
import AppKit
#else
import UIKit
#endif

enum Clipboard {
    /// The text on the clipboard, if any (a drop of the clipboard, "Inbox and drops").
    @MainActor static func text() -> String? {
        #if os(macOS)
        return NSPasteboard.general.string(forType: .string)
        #else
        return UIPasteboard.general.string
        #endif
    }

    /// Copies `text`. Secrets leave the clipboard after 60 s where the
    /// platform allows it.
    @MainActor static func copy(_ text: String, secret: Bool) {
        Haptics.tap()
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
