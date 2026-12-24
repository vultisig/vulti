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
        let pb = NSPasteboard.general
        put(text, secret: secret, on: pb)
        guard secret else { secretCount = nil; return }
        let count = pb.changeCount
        secretCount = count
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

    #if os(macOS)
    /// What clipboard managers look for (nspasteboard.org): a password, not to be kept or shown.
    static let concealed = NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")
    static let transient = NSPasteboard.PasteboardType("org.nspasteboard.TransientType")

    /// Puts `text` on `pb`. A secret stays on this Mac (no Universal
    /// Clipboard) and is marked for clipboard managers to leave out.
    static func put(_ text: String, secret: Bool, on pb: NSPasteboard) {
        guard secret else {
            pb.clearContents()
            pb.setString(text, forType: .string)
            return
        }
        pb.prepareForNewContents(with: .currentHostOnly)
        pb.declareTypes([.string, concealed, transient], owner: nil)
        pb.setString(text, forType: .string)
        pb.setString("", forType: concealed)
        pb.setString("", forType: transient)
    }

    /// The clipboard's change count after Vulti's last copy of a secret.
    @MainActor private static var secretCount: Int?

    /// Vulti quits: its 60 s timer goes with it, so a copied secret goes now.
    @MainActor static func clearSecret() {
        guard let secretCount, NSPasteboard.general.changeCount == secretCount else { return }
        NSPasteboard.general.clearContents()
    }
    #endif
}
