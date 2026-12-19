// The emergency key's screens (docs/APP-UI.md "Export emergency key",
// "Opening with the emergency key"), laid out like Rename vault and Unlock.
import CoreImage
import CoreImage.CIFilterBuiltins
import ImageIO
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// Settings: Export emergency key, with its line.
struct EmergencySettingsSection: View {
    var twoDevices = false
    let export: () -> Void
    var body: some View {
        Section {
            Button("Export emergency key", action: export)
        } footer: {
            Text(twoDevices ? "For when one of your devices is lost. Needs both devices."
                            : "For when two of your devices are lost. Needs all three devices.")
        }
    }
}

/// Picture or QR code; for the QR, the passphrase twice. Then Export. After
/// a two-device setup (`setup`): Save your emergency key, Make key, Not now.
struct ExportEmergencyView: View {
    @ObservedObject var model: AppModel
    var setup = false
    let cancel: () -> Void
    let export: (EmergencyForm) -> Void
    @State private var asPicture = true
    @State private var passphrase = ""
    @State private var again = ""
    @FocusState private var focused: Bool
    @FocusState private var focusedAgain: Bool

    /// One-device setup: the QR code, always; no choice of form.
    private var one: Bool { setup && model.oneStep != nil }

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 14) {
                Badge(systemImage: "key.fill")
                if one {
                    Guide(title: "Your QR code",
                          hint: "You'll scan it each time you open the vault")
                } else if setup {
                    Guide(title: "Make an emergency key",
                          hint: "If you lose a device, it gets you back in")
                } else {
                    Guide(title: "Export emergency key",
                          hint: model.twoDeviceVault ? "Replaces the current key. Needs both devices"
                                                     : "Replaces the current key. Needs all three devices")
                }
            }
            VStack(spacing: 14) {
                if !one {
                    Picker("Form", selection: $asPicture) {
                        Text("Picture").tag(true)
                        Text("QR code").tag(false)
                    }
                    .pickerStyle(.segmented)
                    .labelsHidden()
                }
                if asPicture && !one {
                    Warning(EmergencyCopy.pictureWarning)
                } else {
                    CapsuleField(icon: "key", prompt: "Passphrase", text: $passphrase, focused: $focused, secure: true)
                        .onSubmit { focusedAgain = true }
                    CapsuleField(icon: "key", prompt: "Repeat passphrase", text: $again, focused: $focusedAgain, secure: true)
                        .onSubmit(submit)
                    if let why = problem { Hint(why) }
                    Warning("You'll need this passphrase to use the key. It can't be recovered.")
                }
            }
            .frame(maxWidth: 400)
            VStack(spacing: 8) {
                Primary(setup ? "Make key" : "Export", action: submit).disabled(!valid)
                // Setup: the key is saved here or on the other device; no Not now.
                // One device: there is no other device, and no Not now.
                if one { Quiet("Cancel", action: cancel) }
                else if setup { Quiet("Saved on my other device") { model.keySavedElsewhere() } }
                else { Quiet("Cancel", action: cancel) }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onChange(of: asPicture) { _, picture in if !picture { focused = true } }
        .onAppear { if one { asPicture = false; focused = true } }
    }

    /// What to say under the fields, once there is something to say.
    private var problem: String? {
        guard !passphrase.isEmpty else { return nil }
        if let why = EmergencyKeys.problem(passphrase, name: model.vaultName) { return why }
        if !again.isEmpty && again != passphrase { return "The two are not the same" }
        return nil
    }

    private var valid: Bool {
        (asPicture && !one) || (EmergencyKeys.problem(passphrase, name: model.vaultName) == nil && again == passphrase)
    }

    private func submit() {
        guard valid else { return }
        export(asPicture && !one ? .picture : .qr(passphrase: passphrase))
    }
}

enum EmergencyCopy {
    static let pictureWarning =
        "With one of your devices, this picture opens the vault. Keep it off your devices."
    static let qrWarning =
        "With its passphrase and one of your devices, this opens the vault. Keep it off your devices."
    /// One-device vaults (docs/APP-UI.md "Adding a vault").
    static let oneQRWarning =
        "With its passphrase and this device, this opens the vault. Print it, or keep it on another screen. Not on this device."
    static let onePictureWarning =
        "With this device, this picture opens the vault, with no passphrase. Keep it off this device, somewhere other than the QR code."
    /// Under the picture when more than one device took part: one picture, the same everywhere.
    /// In place of Done or Check key until every device has the picture.
    static let waiting = "Waiting for every device to get this picture"
    static let sameKey = "Do not proceed unless all devices have the same key displayed here"
}

/// A line that must be read: a warning sign and the text, tinted.
struct Warning: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Label(text, systemImage: "exclamationmark.triangle.fill")
            .font(.callout.weight(.medium))
            .foregroundStyle(Palette.review)
            .padding(.horizontal, 16).padding(.vertical, 12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Palette.review.opacity(0.12), in: RoundedRectangle(cornerRadius: 16))
    }
}

/// The picture as a file for the share sheet (Save Image, Save to Files,
/// Print): the bytes as made, no metadata. A PNG; a picture another device
/// sent is a JPEG, as it came.
struct PicturePNG: Transferable {
    let data: Data
    var name = "Picture.png"
    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: .png) { $0.data }
            // The system adds ".png" for the type: name it without, or it drops as "Picture.png.png".
            .suggestedFileName { ($0.name as NSString).deletingPathExtension }
            .exportingCondition { PictureCodec.isPNG($0.data) }
        DataRepresentation(exportedContentType: .jpeg) { $0.data }
            .suggestedFileName { ($0.name as NSString).deletingPathExtension }
            .exportingCondition { !PictureCodec.isPNG($0.data) }
    }
}

/// The file name for the key picture `data`: "Picture.png", or "Picture.jpg" for a JPEG another device sent.
func pictureFileName(_ data: Data) -> String { PictureCodec.isPNG(data) ? "Picture.png" : "Picture.jpg" }

extension View {
    /// `keyDraggable` when the PNG was made.
    @ViewBuilder func keyDraggableIf(_ png: Data?, image: CGImage?, name: String) -> some View {
        if let png, let image { keyDraggable(png, name: name, preview: Image(decorative: image, scale: 1)) } else { self }
    }

    /// The key's QR or picture can be dragged out (Mac, iPad): it drops as
    /// the PNG Save to Files writes, named `name` (docs/APP-UI.md).
    func keyDraggable(_ png: Data, name: String, preview: Image) -> some View {
        draggable(PicturePNG(data: png, name: name)) {
            preview.resizable().interpolation(.high).aspectRatio(1, contentMode: .fit)
                .frame(width: 120, height: 120)
                .clipShape(RoundedRectangle(cornerRadius: 6))
        }
    }
}

/// Save to Files: the system "save as" dialog with the key's PNG, so it can
/// go to a folder of the user's choosing (iCloud Drive, a USB stick).
struct SaveKeyFileButton: View {
    let png: Data
    let name: String
    @State private var saving = false

    var body: some View {
        Button { saving = true } label: { Label("Save to Files", systemImage: "folder") }
            .buttonStyle(KeyActionStyle())
            .fileExporter(isPresented: $saving, document: ExportedFile(data: png),
                          contentType: PictureCodec.isPNG(png) ? .png : .jpeg, defaultFilename: name) { _ in }
    }
}

/// The key screens' smaller actions (Save image, Save to Files): a gold
/// word with its icon, side by side under the key, so the screen fits
/// without scrolling.
struct KeyActionStyle: ButtonStyle {
    @Environment(\.isEnabled) private var enabled
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .font(.body.weight(.medium))
            .lineLimit(1)
            .foregroundStyle(Palette.primary)
            .padding(.horizontal, 12)
            .frame(height: 44)
            .opacity(enabled ? 1 : 0.4)
            .contentShape(Rectangle())
            .pressEffect(configuration.isPressed)
    }
}

/// The key's picture or QR on its screen: small enough that the screen
/// fits a phone without scrolling.
enum KeyArt {
    static let side: CGFloat = 220
}

/// The picture key: first the picture it goes in (Upload, or one from the
/// gallery), then that picture with the key hidden in it: Choose another
/// (on the picture), Save image, Save to Files, Done.
struct EmergencyPictureScreen: View {
    @ObservedObject var model: AppModel

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                if model.oneStep == .picture {
                    Guide(title: "Your picture key", hint: model.keyPicture == nil
                          ? "Choose a picture to hide it in" : "Your spare, for when the QR code is lost")
                } else {
                    Guide(title: "Your emergency key",
                          hint: model.keyPicture == nil ? "Choose a picture to hide it in"
                              : model.pictureFrom.map(PictureKeyLink.Copy.shownFrom))
                }
                if let line = model.keyNotConfirmed { Hint(line) }
                if let picture = model.keyPicture {
                    Image(decorative: picture.image, scale: 1)
                        .resizable()
                        .interpolation(.high)
                        .aspectRatio(contentMode: .fit)
                        .frame(maxWidth: KeyArt.side * 1.4, maxHeight: KeyArt.side)
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                        .keyDraggable(picture.png, name: pictureFileName(picture.png), preview: Image(decorative: picture.image, scale: 1))
                        .fullScreenOnTap(Image(decorative: picture.image, scale: 1).resizable().interpolation(.high))
                        .overlay(alignment: .bottomTrailing) {
                            // The same key, in another picture (while it is held here).
                            if model.canChooseAnotherPicture { Button { model.chooseAnotherPicture() } label: {
                                Image(systemName: "photo.on.rectangle.angled")
                                    .font(.body.weight(.semibold))
                                    .foregroundStyle(Palette.onPrimary)
                                    .frame(width: 40, height: 40)
                                    .background(Palette.primary, in: Circle())
                            }
                            .buttonStyle(.press)
                            .padding(8)
                            .accessibilityLabel("Choose another picture") }
                        }
                    Warning(model.oneStep == .picture ? EmergencyCopy.onePictureWarning : EmergencyCopy.pictureWarning)
                        .frame(maxWidth: 400)
                    if model.oneStep != .picture {
                        Warning(EmergencyCopy.sameKey).frame(maxWidth: 400)
                    }
                    HStack(spacing: 4) {
                        ShareLink(item: PicturePNG(data: picture.png),
                                  preview: SharePreview("Picture", image: Image(decorative: picture.image, scale: 1))) {
                            Label("Save image", systemImage: "square.and.arrow.down")
                        }
                        .buttonStyle(KeyActionStyle())
                        SaveKeyFileButton(png: picture.png, name: pictureFileName(picture.png))
                    }
                    if model.oneStep != .picture && model.keyWaiting {
                        // Not every device has the picture yet: no way on, which would cut it off.
                        Hint(EmergencyCopy.waiting)
                    } else if model.keyCheck != nil {
                        CheckKeyButtons(model: model)
                    } else {
                        Primary("Done") { model.done() }
                    }
                } else {
                    PictureChoice(model: model)
                }
            }
            .padding(.horizontal, 24)
            .padding(.vertical, 16)
            .frame(maxWidth: .infinity)
        }
    }
}

/// Choosing the picture the key is hidden in: Upload (Photos, Files), or
/// one of the gallery's pictures. Hiding takes seconds; a picture that
/// can't hold the key is refused with a line, and another can be tried.
struct PictureChoice: View {
    @ObservedObject var model: AppModel
    @State private var photos = false
    @State private var files = false
    @State private var item: PhotosPickerItem?
    @State private var thumbs: [Int: CGImage] = [:]

    private static let thumb: CGFloat = 96

    var body: some View {
        VStack(spacing: 14) {
            if model.hidingPicture {
                VStack(spacing: 10) {
                    ProgressView()
                    Text("Hiding the key in your picture")
                        .font(.callout)
                        .foregroundStyle(.secondary)
                }
                .frame(height: 120)
            } else {
                Menu {
                    Button { photos = true } label: { Label("Photos", systemImage: "photo.on.rectangle") }
                    Button { files = true } label: { Label("Files", systemImage: "folder") }
                } label: {
                    Label("Upload a picture", systemImage: "square.and.arrow.up")
                        .font(.body.weight(.semibold))
                        .foregroundStyle(Palette.onPrimary)
                        .frame(maxWidth: 400, minHeight: 50)
                        .background(Palette.primary, in: Capsule())
                }
                .menuStyle(.borderlessButton)
                .menuIndicator(.hidden)
                .frame(maxWidth: 400)
                if let why = model.pictureError { Hint(why) }
                Text("Or pick one")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(.secondary)
                LazyVGrid(columns: [GridItem(.adaptive(minimum: Self.thumb), spacing: 10)], spacing: 10) {
                    ForEach(0 ..< KeyGallery.count, id: \.self) { i in
                        Button { model.hideInGallery(i) } label: { tile(i) }
                            .buttonStyle(.press)
                            .accessibilityLabel("\(KeyGallery.style(i)) picture \(i + 1)")
                    }
                }
                .frame(maxWidth: 560)
            }
            if model.keyCheck != nil, model.oneStep == nil {
                Quiet("Not now") { model.keyNotNow() }
            } else if model.oneStep == nil {
                Quiet("Cancel") { model.done() }
            }
        }
        .photosPicker(isPresented: $photos, selection: $item, matching: .images, preferredItemEncoding: .current)
        .onChange(of: item) { _, picked in
            guard let picked else { return }
            item = nil
            Task { if let data = try? await picked.loadTransferable(type: Data.self) { model.hideInUploaded(data) } }
        }
        .fileImporter(isPresented: $files, allowedContentTypes: [.image]) { result in
            guard case .success(let url) = result else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let data = try? Data(contentsOf: url) { model.hideInUploaded(data) }
        }
        .onDrop(of: [.image], isTargeted: nil) { providers in
            guard let p = providers.first else { return false }
            _ = p.loadDataRepresentation(for: .image) { data, _ in
                if let data { Task { @MainActor in model.hideInUploaded(data) } }
            }
            return true
        }
    }

    @ViewBuilder private func tile(_ i: Int) -> some View {
        Group {
            if let image = thumbs[i] {
                Image(decorative: image, scale: 1).resizable().interpolation(.high)
            } else {
                Rectangle().fill(.quaternary)
            }
        }
        .aspectRatio(1, contentMode: .fit)
        .clipShape(RoundedRectangle(cornerRadius: 8))
        .task {
            guard thumbs[i] == nil else { return }
            let side = Int(Self.thumb * 2)
            thumbs[i] = await Task.detached(priority: .utility) { KeyGallery.thumbnail(i, side: side) }.value
        }
    }
}

/// On Scan, after a few seconds with no code read: a picture emergency key
/// cannot be read through the camera, only from the image itself.
struct ScanPictureHint: View {
    @State private var shown = false

    var body: some View {
        Group {
            if shown {
                Text("An emergency key picture can't be scanned. Choose the image instead.")
                    .font(.callout)
                    .multilineTextAlignment(.center)
                    .padding(.horizontal, 14).padding(.vertical, 8)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                    .transition(.opacity)
            }
        }
        .task {
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            withAnimation { shown = true }
        }
    }
}

/// Choose image, on Scan: a picture of the emergency key, or a saved
/// Vulti QR, from Photos or Files. `icon`: the gallery square over the
/// phone's camera, beside Cancel.
struct ChoosePictureButton: View {
    @ObservedObject var model: AppModel
    var icon = false
    /// The button's words, when not the icon.
    var label = "Choose image"
    @State private var photos = false
    @State private var files = false
    @State private var item: PhotosPickerItem?

    var body: some View {
        Menu {
            Button { photos = true } label: { Label("Photos", systemImage: "photo.on.rectangle") }
            Button { files = true } label: { Label("Files", systemImage: "folder") }
        } label: {
            if icon {
                Image(systemName: "photo.on.rectangle")
                    .font(.title2)
                    .foregroundStyle(.white)
                    .frame(width: 56, height: 56)
                    .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
                    .accessibilityLabel("Choose image")
            } else {
                Label(label, systemImage: "photo")
            }
        }
        .menuStyle(.borderlessButton)
        .fixedSize()
        .photosPicker(isPresented: $photos, selection: $item, matching: .images, preferredItemEncoding: .current)
        .onChange(of: item) { _, picked in
            guard let picked else { return }
            item = nil
            Task {
                if let data = try? await picked.loadTransferable(type: Data.self) { model.scanImage(data) }
            }
        }
        .fileImporter(isPresented: $files, allowedContentTypes: [.image]) { result in
            guard case .success(let url) = result else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let data = try? Data(contentsOf: url) { model.scanImage(data) }
        }
    }
}

/// Two-device vaults: Check key instead of Done. The key must be checked
/// (or, at setup, saved on the other device); there is no Not now. One
/// device: Next on the QR code, Check both on the picture key.
struct CheckKeyButtons: View {
    @ObservedObject var model: AppModel
    var body: some View {
        switch model.oneStep {
        case .qr: Primary("Next") { model.showPictureKey() }
        case .picture: Primary("Check both") { model.startKeyCheck() }
        default: Primary("Check key") { model.startKeyCheck() }
        }
    }
}

/// Another device made the picture key first (docs/APP-UI.md "Export
/// emergency key"): "Picture key made on <device>" / "Receiving the
/// picture" until that device's picture arrives (then the picture screen
/// shows it), with no way on; Done, or Check key where the run ends with
/// the check (it reads the saved picture back), once nothing more can come.
struct PictureMadeElsewhereView: View {
    @ObservedObject var model: AppModel
    let by: String

    var body: some View {
        VStack(spacing: 24) {
            Badge(systemImage: "photo")
            Guide(title: PictureKeyLink.Copy.madeOn(by))
            if model.receivingPicture {
                VStack(spacing: 10) {
                    ProgressView()
                    Text(PictureKeyLink.Copy.receiving)
                        .font(.callout)
                        .foregroundStyle(.secondary)
                }
            }
            // No way on while the picture is coming: it replaces this screen.
            if model.receivingPicture {
                EmptyView()
            } else if model.keyCheck != nil {
                Primary("Check key") { model.startKeyCheck() }
            } else {
                Primary("Done") { model.done() }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// A guest's connection to the host closed before any picture was made
/// here: the picture key is gone from this device.
struct NoPictureHereView: View {
    @ObservedObject var model: AppModel
    let hint: String

    var body: some View {
        VStack(spacing: 24) {
            Badge(systemImage: "photo")
            Guide(title: PictureKeyLink.Copy.noPicture, hint: hint)
            Primary("Done") { model.done() }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// The key just made: its QR, Save image, Save to Files, Done (or, in a
/// two-device vault, Check key).
struct EmergencyKeyScreen: View {
    let qr: String
    @ObservedObject var model: AppModel

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                Guide(title: model.oneStep == .qr ? "Your QR code" : "Your emergency key")
                if let line = model.keyNotConfirmed { Hint(line) }
                let image = EmergencyImage.render(qr)
                let png = image.flatMap(EmergencyImage.png)
                QRImage(text: qr)
                    .frame(width: KeyArt.side, height: KeyArt.side)
                    .keyDraggableIf(png, image: image, name: "Emergency key.png")
                    .fullScreenOnTap(QRImage(text: qr))
                Warning(model.oneStep == .qr ? EmergencyCopy.oneQRWarning : EmergencyCopy.qrWarning)
                    .frame(maxWidth: 400)
                if let image {
                    let picture = Image(decorative: image, scale: 1)
                    HStack(spacing: 4) {
                        ShareLink(item: picture, preview: SharePreview("Vulti emergency key", image: picture)) {
                            Label("Save image", systemImage: "square.and.arrow.down")
                        }
                        .buttonStyle(KeyActionStyle())
                        if let png {
                            SaveKeyFileButton(png: png, name: "Emergency key.png")
                        }
                    }
                }
                if model.keyCheck != nil {
                    CheckKeyButtons(model: model)
                } else {
                    Primary("Done") { model.done() }
                }
            }
            .padding(.horizontal, 24)
            .padding(.vertical, 16)
            .frame(maxWidth: .infinity)
        }
    }
}

/// Check your emergency key (two-device vaults): the saved picture (Choose
/// image or a drop), or the printed QR (Scan), whose passphrase is then
/// asked.
struct CheckKeyView: View {
    @ObservedObject var model: AppModel
    let text: String?
    @State private var passphrase = ""
    @FocusState private var focused: Bool

    var body: some View {
        VStack(spacing: 24) {
            VStack(spacing: 14) {
                Badge(systemImage: "checkmark.shield")
                Guide(title: title,
                      hint: text != nil ? "Enter its passphrase" : picture ? (restoring ? Self.restorePictureHint : Self.pictureHint)
                          : "Scan the QR you saved, or choose its image")
            }
            if let why = model.checkError {
                Label(why, systemImage: "xmark.circle.fill")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(.red)
            }
            if let text {
                CapsuleField(icon: "key", prompt: "Passphrase", text: $passphrase, focused: $focused, secure: true)
                    .onSubmit { check(text) }
                    .frame(maxWidth: 400)
                Primary("Check") { check(text) }
                    .disabled(passphrase.trimmingCharacters(in: .whitespaces).isEmpty)
            } else {
                // The way to read back the kind of key just made comes first.
                ButtonPair {
                    if picture { ChoosePictureButton(model: model) }
                    Button { model.scanForCheck() } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                        .buttonStyle(SecondaryStyle())
                    if !picture { ChoosePictureButton(model: model) }
                }
            }
            if restoring { Quiet("Cancel") { model.cancelRestore() } }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onAppear { if text != nil { focused = true } }
    }

    private var picture: Bool { model.checkingPicture }
    /// Restore on a new device: this reads the other key.
    private var restoring: Bool { model.restoring != nil }

    private var title: String {
        if restoring { return picture ? "Your picture key" : "Your QR code" }
        switch model.oneStep {
        case .checkQR: return "Check your QR code"
        case .checkPicture: return "Check your picture key"
        default: return "Check your emergency key"
        }
    }

    #if os(macOS)
    private static let pictureHint = "Choose or drop the picture you saved"
    private static let restorePictureHint = "Choose or drop its image"
    #else
    private static let pictureHint = "Choose the picture you saved"
    private static let restorePictureHint = "Choose its image"
    #endif

    private func check(_ text: String) {
        guard !passphrase.trimmingCharacters(in: .whitespaces).isEmpty else { return }
        model.checkPassphrase(text, passphrase: passphrase)
    }
}

/// At the top of the list while a two-device vault's key is not checked.
struct KeyUnsavedBanner: View {
    @ObservedObject var model: AppModel
    var body: some View {
        Section {
            HStack(spacing: 10) {
                Label("Your emergency key is not saved. With two devices it is the only way back if one is lost.",
                      systemImage: "exclamationmark.triangle.fill")
                    .foregroundStyle(Palette.review)
                Spacer(minLength: 8)
                Button("Export emergency key") { model.screen = .emergencyForm(setup: false) }
                    #if os(iOS)
                    .buttonStyle(.borderless)
                    #endif
            }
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

    /// The picture as PNG bytes, with no metadata.
    static func png(_ image: CGImage) -> Data? {
        let out = NSMutableData()
        guard let dest = CGImageDestinationCreateWithData(out, UTType.png.identifier as CFString, 1, nil) else { return nil }
        CGImageDestinationAddImage(dest, image, nil)
        return CGImageDestinationFinalize(dest) ? out as Data : nil
    }
}

/// A scanned key: its passphrase and the vault's name, then Open. From a
/// picture (`text` nil): the vault's name only.
struct EmergencyOpenView: View {
    @ObservedObject var model: AppModel
    let text: String?
    @State private var passphrase = ""
    @State private var name = ""
    @FocusState private var focused: Bool
    @FocusState private var focusedName: Bool

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 14) {
                Badge(systemImage: "key.fill")
                Guide(title: "Emergency key", hint: text == nil ? "Your vault name" : "Its passphrase, and your vault name")
            }
            VStack(spacing: 14) {
                if text != nil {
                    CapsuleField(icon: "key", prompt: "Passphrase", text: $passphrase, focused: $focused, secure: true)
                        .onSubmit { focusedName = true }
                }
                CapsuleField(icon: "lock", prompt: "Vault name", text: $name, focused: $focusedName, secure: true)
                    .onSubmit(submit)
            }
            .frame(maxWidth: 400)
            VStack(spacing: 8) {
                Primary("Open", action: submit).disabled(!valid)
                Button("Cancel", role: .cancel) { model.done() }
                    .buttonStyle(.press)
                    .foregroundStyle(Palette.primary)
                    .frame(width: PageButton.width, height: 44)
                    .contentShape(Rectangle())
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onAppear { if text == nil { focusedName = true } else { focused = true } }
    }

    private var valid: Bool {
        (text == nil || !passphrase.trimmingCharacters(in: .whitespaces).isEmpty) && VaultNames.valid(name)
    }

    private func submit() {
        guard valid else { return }
        model.openWithEmergencyKey(text, passphrase: passphrase, name: name)
    }
}

/// The bar at the foot of the list, in place of "Not linked", while a
/// vault opened with the emergency key is open: there is no link.
struct EmergencyStatus: View {
    @ObservedObject var model: AppModel
    var body: some View {
        HStack(spacing: 8) {
            Label("Opened with your key", systemImage: "key.fill")
                .foregroundStyle(model.oneDeviceVault ? .secondary : Palette.review)
            Button("Add device") { model.addDevice() }
                .buttonStyle(.borderless)
                .foregroundStyle(Palette.primary)
        }
        .font(.caption)
    }
}

/// The key's picture or QR: tapped, it fills the screen on white with
/// nothing else (no status bar or buttons), for a screenshot; a tap closes
/// it (docs/APP-UI.md, the key screen).
struct FullScreenOnTap<Big: View>: ViewModifier {
    let big: Big
    @State private var shown = false

    func body(content: Content) -> some View {
        content
            .onTapGesture { shown = true }
            .accessibilityAddTraits(.isButton)
            .accessibilityHint("Shows it full screen")
            #if os(iOS)
            .fullScreenCover(isPresented: $shown) { page }
            #else
            .sheet(isPresented: $shown) { page.frame(minWidth: 640, minHeight: 640) }
            #endif
    }

    private var page: some View {
        ZStack {
            Color.white.ignoresSafeArea()
            big.aspectRatio(1, contentMode: .fit).padding(16)
        }
        .contentShape(Rectangle())
        .onTapGesture { shown = false }
        #if os(iOS)
        .statusBarHidden()
        .persistentSystemOverlays(.hidden)
        #endif
    }
}

extension View {
    func fullScreenOnTap<Big: View>(_ big: Big) -> some View { modifier(FullScreenOnTap(big: big)) }
}

/// One-device setup, after the code and key are checked: Back up your vault. The
/// keys open the vault but hold none of it (docs/APP-UI.md "Adding a
/// vault", step 4).
struct KeepBackupView: View {
    @ObservedObject var model: AppModel
    @State private var document: ExportDocument?
    @State private var name = ""
    @State private var exporting = false
    @State private var busy = false

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 14) {
                Badge(systemImage: "externaldrive.badge.checkmark")
                Guide(title: "Back up your vault",
                      hint: "Your keys open the vault but hold none of it. If this device is lost, only a backup brings your passwords back.")
            }
            VStack(spacing: 8) {
                Primary("Save encrypted backup…", action: save).disabled(busy)
                Quiet("Not now") { model.backupStepDone() }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .fileExporter(isPresented: $exporting, document: document, contentType: .data, defaultFilename: name) { result in
            document = nil
            VaultBackup.sweep(named: name)
            switch result {
            case .success:
                model.backupSaved()
                model.backupStepDone()
            case .failure(let e):
                if (e as NSError).code != NSUserCancelledError { model.error = BackupError.describe(e) }
            }
        }
    }

    private func save() {
        busy = true
        Task {
            if let made = await model.makeBackup(withFiles: false) {
                name = VaultBackup.fileName()
                document = ExportDocument(data: made.data)
                exporting = true
            }
            busy = false
        }
    }
}

/// One-device vaults, the list's top line after an unlock (docs/APP-UI.md
/// "Vault list"): the vault changed since its last backup, which is over 7
/// days old (or there is none). Back up saves one here; Not now hides the
/// line until the next unlock.
struct BackupDueBanner: View {
    @ObservedObject var model: AppModel
    @State private var document: ExportDocument?
    @State private var name = ""
    @State private var exporting = false
    @State private var busy = false

    var body: some View {
        Section {
            VStack(alignment: .leading, spacing: 10) {
                Label((model.stored?.backup.mark == nil ? "No backup yet. " : "Back up your vault. ")
                      + "Your keys don't hold your passwords; a backup does.",
                      systemImage: "externaldrive.badge.exclamationmark")
                    .foregroundStyle(Palette.review)
                HStack(spacing: 16) {
                    Button("Back up", action: save).disabled(busy)
                    Button("Not now") { model.backupLaterThisUnlock() }
                }
                #if os(iOS)
                .buttonStyle(.borderless)
                #endif
            }
        }
        .fileExporter(isPresented: $exporting, document: document, contentType: .data, defaultFilename: name) { result in
            document = nil
            VaultBackup.sweep(named: name)
            switch result {
            case .success: model.backupSaved()
            case .failure(let e):
                if (e as NSError).code != NSUserCancelledError { model.error = BackupError.describe(e) }
            }
        }
    }

    private func save() {
        busy = true
        Task {
            if let made = await model.makeBackup(withFiles: true) {
                name = VaultBackup.fileName()
                document = ExportDocument(data: made.data)
                exporting = true
            }
            busy = false
        }
    }
}

/// Restore on a new device (docs/APP-UI.md): a key opened where there is
/// no vault of that name. Choose backup, then the other key.
struct RestoreOfferView: View {
    @ObservedObject var model: AppModel
    @State private var choosing = false

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 14) {
                Badge(systemImage: "externaldrive.badge.timemachine")
                Guide(title: "No vault here", hint: "Restore it from a backup and your other key")
            }
            if let why = model.checkError {
                Label(why, systemImage: "xmark.circle.fill")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(.red)
            }
            VStack(spacing: 8) {
                Primary("Choose backup") { choosing = true }
                Quiet("Cancel") { model.cancelRestore() }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.data]) { result in
            if case .success(let url) = result { model.restoreBackupChosen(url) }
        }
    }
}

/// One-device setup, last: Add a second device, or Not now to the list.
/// After this the list's footer offers Add device at every unlock.
struct SecondDeviceView: View {
    @ObservedObject var model: AppModel

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 14) {
                Badge(systemImage: "laptopcomputer.and.iphone")
                Guide(title: "Add a second device",
                      hint: "With a second device, losing one isn't the end, and you won't need a key to open the vault.")
            }
            VStack(spacing: 8) {
                Primary("Add device") { model.addDevice() }
                Quiet("Not now") { model.done() }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}
