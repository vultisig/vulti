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
            .font(.title3.weight(.semibold))
            .padding(.horizontal, 12)
        }
        .buttonStyle(.borderedProminent)
        .controlSize(.extraLarge)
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

struct Hint: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).font(.callout).foregroundStyle(.secondary).multilineTextAlignment(.center)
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
                        .accessibilityLabel(reveal ? "Hide" : "Reveal")
                }
                Button("Copy") { Clipboard.copy(value, secret: secret) }
                    .buttonStyle(.borderless)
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
