import AVFoundation
import AppKit
import SwiftUI
import Vision

/// The Mac's camera, reporting the first QR code it reads (the same view as
/// the phone's `QRScanner`). The preview is mirrored, like a mirror, so the
/// code is easy to hold in frame.
struct QRScanner: NSViewRepresentable {
    let onCode: (String) -> Void

    func makeNSView(context: Context) -> ScannerView {
        let v = ScannerView()
        v.onCode = onCode
        v.start()
        return v
    }

    func updateNSView(_ view: ScannerView, context: Context) {}

    static func dismantleNSView(_ view: ScannerView, coordinator: ()) { view.stop() }
}

final class ScannerView: NSView, AVCaptureVideoDataOutputSampleBufferDelegate {
    var onCode: ((String) -> Void)?
    private let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "vulti.camera")
    private let frames = DispatchQueue(label: "vulti.camera.frames")
    private var preview: AVCaptureVideoPreviewLayer?
    private var delivered = false
    private var lastLook = Date.distantPast

    override init(frame: NSRect) {
        super.init(frame: frame)
        wantsLayer = true
        layer?.backgroundColor = NSColor.black.cgColor
    }

    required init?(coder: NSCoder) { fatalError() }

    func start() {
        AVCaptureDevice.requestAccess(for: .video) { granted in
            DispatchQueue.main.async { granted ? self.configure() : self.showDenied() }
        }
    }

    func stop() { sessionQueue.async { self.session.stopRunning() } }

    private func configure() {
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else {
            showDenied()
            return
        }
        session.addInput(input)
        // The most pixels the camera gives: a phone held at arm's length is small in the frame.
        session.sessionPreset = [.hd4K3840x2160, .hd1920x1080, .high].first { session.canSetSessionPreset($0) } ?? .high
        let output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true
        output.setSampleBufferDelegate(self, queue: frames)
        guard session.canAddOutput(output) else { return }
        session.addOutput(output)
        let layer = AVCaptureVideoPreviewLayer(session: session)
        layer.videoGravity = .resizeAspectFill
        layer.frame = bounds
        layer.autoresizingMask = [.layerWidthSizable, .layerHeightSizable]
        if let c = layer.connection, c.isVideoMirroringSupported {
            c.automaticallyAdjustsVideoMirroring = false
            c.isVideoMirrored = true
        }
        self.layer?.addSublayer(layer)
        preview = layer
        sessionQueue.async { self.session.startRunning() }
    }

    private func showDenied() {
        let label = NSTextField(labelWithString: "No camera. Allow Vulti in System Settings > Privacy & Security > Camera.")
        label.textColor = .white
        label.alignment = .center
        label.translatesAutoresizingMaskIntoConstraints = false
        addSubview(label)
        NSLayoutConstraint.activate([label.centerXAnchor.constraint(equalTo: centerXAnchor),
                                     label.centerYAnchor.constraint(equalTo: centerYAnchor),
                                     label.widthAnchor.constraint(lessThanOrEqualTo: widthAnchor, constant: -32)])
    }

    override func layout() {
        super.layout()
        preview?.frame = bounds
    }

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer,
                       from connection: AVCaptureConnection) {
        // A few looks a second is plenty, and keeps the fan quiet.
        guard !delivered, Date().timeIntervalSince(lastLook) > 0.2,
              let pixels = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        lastLook = Date()
        let request = VNDetectBarcodesRequest()
        request.symbologies = [.qr]
        try? VNImageRequestHandler(cvPixelBuffer: pixels, options: [:]).perform([request])
        guard let code = request.results?.compactMap(\.payloadStringValue).first else { return }
        delivered = true
        sessionQueue.async { self.session.stopRunning() }
        DispatchQueue.main.async {
            NSHapticFeedbackManager.defaultPerformer.perform(.generic, performanceTime: .now)
            self.onCode?(code)
        }
    }
}
