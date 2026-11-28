// The emergency key's screens (docs/APP-UI.md "Export emergency key",
// "Opening with the emergency key"), laid out like Rename vault and Unlock.
import CoreImage
import CoreImage.CIFilterBuiltins
import SwiftUI

/// Settings: Export emergency key, with its line.
struct EmergencySettingsSection: View {
    let export: () -> Void
    var body: some View {
        Section {
            Button("Export emergency key", action: export)
        } footer: {
            Text("For when two of your devices are lost. Needs all three devices, on this Wi-Fi.")
        }
    }
}

/// The passphrase, twice, then Export.
struct ExportEmergencyView: View {
    @ObservedObject var model: AppModel
    let cancel: () -> Void
    let export: (String) -> Void
    @State private var passphrase = ""
    @State private var again = ""
    @FocusState private var focused: Bool
    @FocusState private var focusedAgain: Bool

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 14) {
                Badge(systemImage: "key.fill")
                Guide(title: "Export emergency key", hint: "Needs all three devices, on this Wi-Fi")
            }
            VStack(spacing: 14) {
                CapsuleField(icon: "key", prompt: "Passphrase", text: $passphrase, focused: $focused, secure: true)
                    .onSubmit { focusedAgain = true }
                CapsuleField(icon: "key", prompt: "Repeat passphrase", text: $again, focused: $focusedAgain, secure: true)
                    .onSubmit(submit)
                if let why = problem { Hint(why) }
                Label("You need this passphrase to use the key. It cannot be shown or recovered. Do not use the vault's name.",
                      systemImage: "exclamationmark.triangle.fill")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(Palette.review)
                    .padding(.horizontal, 16).padding(.vertical, 12)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(Palette.review.opacity(0.12), in: RoundedRectangle(cornerRadius: 16))
            }
            .frame(maxWidth: 400)
            VStack(spacing: 8) {
                Primary("Export", action: submit).disabled(!valid)
                Button("Cancel", role: .cancel, action: cancel)
                    .buttonStyle(.plain)
                    .foregroundStyle(Palette.primary)
                    .frame(width: PageButton.width, height: 44)
                    .contentShape(Rectangle())
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onAppear { focused = true }
    }

    /// What to say under the fields, once there is something to say.
    private var problem: String? {
        guard !passphrase.isEmpty else { return nil }
        if let why = EmergencyKeys.problem(passphrase, name: model.vaultName) { return why }
        if !again.isEmpty && again != passphrase { return "The two are not the same" }
        return nil
    }

    private var valid: Bool { EmergencyKeys.problem(passphrase, name: model.vaultName) == nil && again == passphrase }

    private func submit() {
        guard valid else { return }
        export(passphrase)
    }
}

/// The key just made: its QR, what to do with it, Save image, Done.
struct EmergencyKeyScreen: View {
    let qr: String
    let done: () -> Void

    var body: some View {
        ScrollView {
            VStack(spacing: 20) {
                Guide(title: "Emergency key",
                      hint: "Keep it away from your devices: print it, or keep the picture somewhere safe. The key, its passphrase and any one of your devices open the vault.")
                QRImage(text: qr)
                Hint("Exporting again or adding a device replaces this key.")
                if let image = EmergencyImage.render(qr) {
                    let picture = Image(decorative: image, scale: 1)
                    ShareLink(item: picture, preview: SharePreview("Vulti emergency key", image: picture)) {
                        Label("Save image", systemImage: "square.and.arrow.down")
                    }
                    .buttonStyle(SecondaryStyle())
                }
                Primary("Done", action: done)
            }
            .padding(24)
            .frame(maxWidth: .infinity)
        }
    }
}

/// The key's QR as a picture big enough to print, with a white margin.
enum EmergencyImage {
    static func render(_ text: String) -> CGImage? {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(text.utf8)
        f.correctionLevel = "M"
        guard let code = f.outputImage else { return nil }
        let scaled = code.transformed(by: CGAffineTransform(scaleX: 12, y: 12))
        let margin: CGFloat = 48
        let canvas = CGRect(x: 0, y: 0, width: scaled.extent.width + 2 * margin, height: scaled.extent.height + 2 * margin)
        let white = CIImage(color: .white).cropped(to: canvas)
        let placed = scaled.transformed(by: CGAffineTransform(translationX: margin, y: margin)).composited(over: white)
        return CIContext().createCGImage(placed, from: canvas)
    }
}

/// A scanned key: its passphrase and the vault's name, then Open.
struct EmergencyOpenView: View {
    @ObservedObject var model: AppModel
    let text: String
    @State private var passphrase = ""
    @State private var name = ""
    @FocusState private var focused: Bool
    @FocusState private var focusedName: Bool

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 14) {
                Badge(systemImage: "key.fill")
                Guide(title: "Emergency key", hint: "Its passphrase, and your vault name")
            }
            VStack(spacing: 14) {
                CapsuleField(icon: "key", prompt: "Passphrase", text: $passphrase, focused: $focused, secure: true)
                    .onSubmit { focusedName = true }
                CapsuleField(icon: "lock", prompt: "Vault name", text: $name, focused: $focusedName, secure: true)
                    .onSubmit(submit)
            }
            .frame(maxWidth: 400)
            VStack(spacing: 8) {
                Primary("Open", action: submit).disabled(!valid)
                Button("Cancel", role: .cancel) { model.done() }
                    .buttonStyle(.plain)
                    .foregroundStyle(Palette.primary)
                    .frame(width: PageButton.width, height: 44)
                    .contentShape(Rectangle())
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onAppear { focused = true }
    }

    private var valid: Bool { !passphrase.trimmingCharacters(in: .whitespaces).isEmpty && VaultNames.valid(name) }

    private func submit() {
        guard valid else { return }
        model.openWithEmergencyKey(text, passphrase: passphrase, name: name)
    }
}

/// At the top of the list of a vault opened with the emergency key.
struct EmergencyBanner: View {
    @ObservedObject var model: AppModel
    var body: some View {
        Section {
            HStack(spacing: 10) {
                Label("Opened with your emergency key", systemImage: "key.fill")
                    .foregroundStyle(Palette.review)
                Spacer(minLength: 8)
                Button("Add device") { model.addDevice() }
                    #if os(iOS)
                    .buttonStyle(.borderless)
                    #endif
            }
        }
    }
}
