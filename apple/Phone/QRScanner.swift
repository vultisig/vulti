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

final class ScannerController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
    var onCode: ((String) -> Void)?
    private let session = AVCaptureSession()
    private var preview: AVCaptureVideoPreviewLayer?
    private var delivered = false
    private let sessionQueue = DispatchQueue(label: "vulti.camera")

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        AVCaptureDevice.requestAccess(for: .video) { granted in
            DispatchQueue.main.async { granted ? self.configure() : self.showDenied() }
        }
    }

    private func configure() {
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
              let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else {
            showDenied()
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

    private func showDenied() {
        let label = UILabel()
        label.text = "No camera"
        label.textColor = .white
        label.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(label)
        NSLayoutConstraint.activate([label.centerXAnchor.constraint(equalTo: view.centerXAnchor),
                                     label.centerYAnchor.constraint(equalTo: view.centerYAnchor)])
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

    var body: some View {
        PhotosPicker(selection: $item, matching: .images) {
            Image(systemName: "photo.on.rectangle")
                .font(.title2)
                .foregroundStyle(.white)
                .frame(width: 56, height: 56)
                .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 14))
        }
        .accessibilityLabel("Choose image")
        .onChange(of: item) { _, picked in
            guard let picked else { return }
            item = nil
            Task {
                let data = try? await picked.loadTransferable(type: Data.self)
                if let code = data.flatMap(QRImageReader.read) { onCode(code) } else { none = true }
            }
        }
        .alert("No code in that image", isPresented: $none) { Button("OK") {} }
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
