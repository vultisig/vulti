import AVFoundation
import CoreImage
import PhotosUI
import SwiftUI
import UIKit

/// Full-screen camera that reports the first QR code it reads.
struct QRScanner: UIViewControllerRepresentable {
    let onCode: (String) -> Void

    func makeUIViewController(context: Context) -> ScannerController {
        let c = ScannerController()
        c.onCode = onCode
        return c
    }

    func updateUIViewController(_ controller: ScannerController, context: Context) {}
}

/// The QR a browser shows to sign in with a passkey from a phone ("FIDO:/…").
/// Only iOS can answer it, over Bluetooth: Vulti's scanner cannot, so it
/// says where to scan it instead.
enum PasskeyCode {
    static func matches(_ code: String) -> Bool { code.uppercased().hasPrefix("FIDO:/") }
    static var note: String { tr("That's a passkey sign-in code. Scan it with the Camera app, then choose Vulti.") }

    /// Hands the code to iOS, as the Camera app does when it reads one: iOS
    /// runs the Bluetooth sign-in and offers the passkey (Vulti's among
    /// them). `refused` when iOS does not take it. There is no way for an
    /// app to open the Camera app, so then only the note is left.
    static func handOff(_ code: String, refused: @escaping () -> Void) {
        guard let url = URL(string: code.trimmingCharacters(in: .whitespacesAndNewlines)) else { return refused() }
        UIApplication.shared.open(url) { ok in if !ok { refused() } }
    }
}

final class ScannerController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onCode: ((String) -> Void)?
    private let session = AVCaptureSession()
    private var preview: AVCaptureVideoPreviewLayer?
    private var delivered = false
    private let sessionQueue = DispatchQueue(label: "vulti.camera")
    private var passkeyNote: UIView?
    private var passkeyHandedOff = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        AVCaptureDevice.requestAccess(for: .video) { granted in
            DispatchQueue.main.async { granted ? self.configure() : self.showDenied(true) }
        }
    }

    private func configure() {
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
              let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else {
            showDenied(false)
            return
        }
        session.addInput(input)
        let output = AVCaptureMetadataOutput()
        guard session.canAddOutput(output) else { return }
        session.addOutput(output)
        output.setMetadataObjectsDelegate(self, queue: .main)
        output.metadataObjectTypes = [.qr]
        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = view.bounds
        view.layer.addSublayer(layer)
        preview = layer
        sessionQueue.async { self.session.startRunning() }
    }

    /// No picture: when Vulti is not allowed the camera, a button opens
    /// Vulti's page in Settings, where Camera can be turned on.
    private func showDenied(_ notAllowed: Bool) {
        let label = UILabel()
        label.text = notAllowed ? tr("Vulti is not allowed to use the camera. Turn on Camera in Settings.") : tr("No camera")
        label.textColor = .white
        label.textAlignment = .center
        label.numberOfLines = 0
        let stack = UIStackView(arrangedSubviews: [label])
        stack.axis = .vertical
        stack.spacing = 16
        stack.alignment = .center
        if notAllowed {
            var config = UIButton.Configuration.filled()
            config.title = tr("Open Settings")
            let button = UIButton(configuration: config, primaryAction: UIAction { _ in
                if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
            })
            stack.addArrangedSubview(button)
        }
        stack.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(stack)
        NSLayoutConstraint.activate([stack.centerXAnchor.constraint(equalTo: view.centerXAnchor),
                                     stack.centerYAnchor.constraint(equalTo: view.centerYAnchor),
                                     stack.widthAnchor.constraint(lessThanOrEqualTo: view.widthAnchor, constant: -48)])
    }

    /// Said once over the camera, which keeps looking for another code.
    private func showPasskeyNote() {
        guard passkeyNote == nil else { return }
        UINotificationFeedbackGenerator().notificationOccurred(.warning)
        let label = UILabel()
        label.text = PasskeyCode.note
        label.textColor = .white
        label.textAlignment = .center
        label.numberOfLines = 0
        label.font = .preferredFont(forTextStyle: .subheadline)
        let box = UIView()
        box.backgroundColor = UIColor.black.withAlphaComponent(0.75)
        box.layer.cornerRadius = 12
        label.translatesAutoresizingMaskIntoConstraints = false
        box.addSubview(label)
        box.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(box)
        NSLayoutConstraint.activate([
            label.leadingAnchor.constraint(equalTo: box.leadingAnchor, constant: 14),
            label.trailingAnchor.constraint(equalTo: box.trailingAnchor, constant: -14),
            label.topAnchor.constraint(equalTo: box.topAnchor, constant: 10),
            label.bottomAnchor.constraint(equalTo: box.bottomAnchor, constant: -10),
            box.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            box.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 64),
            box.widthAnchor.constraint(lessThanOrEqualTo: view.widthAnchor, constant: -40),
        ])
        passkeyNote = box
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        preview?.frame = view.bounds
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        sessionQueue.async { self.session.stopRunning() }
    }

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput objects: [AVMetadataObject],
                        from connection: AVCaptureConnection) {
        guard !delivered,
              let code = objects.compactMap({ $0 as? AVMetadataMachineReadableCodeObject }).first?.stringValue
        else { return }
        if PasskeyCode.matches(code) {
            // Once: iOS takes it from here, or the note says what to do.
            guard !passkeyHandedOff else { return }
            passkeyHandedOff = true
            PasskeyCode.handOff(code) { self.showPasskeyNote() }
            return
        }
        delivered = true
        UINotificationFeedbackGenerator().notificationOccurred(.success)
        sessionQueue.async { self.session.stopRunning() }
        onCode?(code)
    }
}

/// Over the camera: pick a picture from Photos and read the QR code in it
/// (a screenshot of a setup code, say). The system picker needs no access
/// to the photo library; only the chosen picture reaches Vulti.
struct GalleryButton: View {
    let onCode: (String) -> Void
    @State private var item: PhotosPickerItem?
    @State private var none = false
    @State private var passkey = false

    var body: some View {
        PhotosPicker(selection: $item, matching: .images) {
            Image(systemName: "photo.on.rectangle")
                .font(.title2)
                .foregroundStyle(.white)
                .frame(width: 56, height: 56)
                .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
        }
        .accessibilityLabel(tr("Choose image"))
        .onChange(of: item) { _, picked in
            guard let picked else { return }
            item = nil
            Task {
                let data = try? await picked.loadTransferable(type: Data.self)
                if let code = data.flatMap(QRImageReader.read) {
                    if PasskeyCode.matches(code) { PasskeyCode.handOff(code) { passkey = true } } else { onCode(code) }
                } else { none = true }
            }
        }
        .alert(tr("No code in that image"), isPresented: $none) { Button(tr("OK")) {} }
        .alert(tr("Passkey sign-in code"), isPresented: $passkey) { Button(tr("OK")) {} } message: { Text(PasskeyCode.note) }
    }
}

enum QRImageReader {
    static func read(_ data: Data) -> String? {
        guard let image = CIImage(data: data),
              let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil,
                                        options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
        else { return nil }
        return detector.features(in: image).compactMap { ($0 as? CIQRCodeFeature)?.messageString }.first
    }
}
