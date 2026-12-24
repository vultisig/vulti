import AVFoundation
import AppKit
import SwiftUI
import Vision

/// The Mac's camera, reporting the first QR code it reads (the same view as
/// the phone's `QRScanner`). The preview is mirrored, like a mirror, so the
/// code is easy to hold in frame.
struct QRScanner: View {
    let onCode: (String) -> Void
    /// Set when there is no picture: true when Vulti is not allowed the
    /// camera, false when there is no camera.
    @State private var notAllowed: Bool?
    /// A passkey sign-in code was in view: it is not passed on, and a note
    /// says to scan it with the iPhone's Camera app.
    @State private var passkeyCode = false

    var body: some View {
        ZStack(alignment: .top) {
            Color.black
            if let notAllowed {
                // Dark, as on the camera's black: in light mode the button's
                // dark title on a clear bezel cannot be seen there.
                VStack(spacing: 14) {
                    Text(notAllowed
                         ? tr("Vulti is not allowed to use the camera. Allow it in System Settings, then open this again.")
                         : tr("No camera found."))
                        .font(.system(size: 14))
                        .foregroundStyle(.white)
                        .multilineTextAlignment(.center)
                        .frame(maxWidth: 420)
                    if notAllowed {
                        Button(tr("Open Camera Settings")) { ScannerView.openCameraSettings() }
                    }
                }
                .padding(24)
                .environment(\.colorScheme, .dark)
            } else {
                CameraFeed(onCode: onCode, onNoPicture: { notAllowed = $0 }, onPasskeyCode: { passkeyCode = true })
                if passkeyCode {
                    Text(PasskeyCode.note)
                        .font(.system(size: 13))
                        .foregroundStyle(.white)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 10)
                        .background(.black.opacity(0.75), in: RoundedRectangle(cornerRadius: 10))
                        .frame(maxWidth: 440)
                        .padding(14)
                }
            }
        }
    }
}

/// The QR a browser shows to sign in with a passkey from a phone ("FIDO:/…").
/// Only the phone's system can answer it, over Bluetooth: Vulti's scanner
/// cannot, so it says where to scan it instead.
enum PasskeyCode {
    static func matches(_ code: String) -> Bool { code.uppercased().hasPrefix("FIDO:/") }
    static var note: String { tr("That's a passkey sign-in code. Scan it with your iPhone's Camera app, then choose Vulti.") }
}

private struct CameraFeed: NSViewRepresentable {
    let onCode: (String) -> Void
    let onNoPicture: (Bool) -> Void
    let onPasskeyCode: () -> Void

    func makeNSView(context: Context) -> ScannerView {
        let v = ScannerView()
        v.onCode = onCode
        v.onNoPicture = onNoPicture
        v.onPasskeyCode = onPasskeyCode
        v.start()
        return v
    }

    func updateNSView(_ view: ScannerView, context: Context) {}

    static func dismantleNSView(_ view: ScannerView, coordinator: ()) { view.stop() }
}

final class ScannerView: NSView, AVCaptureVideoDataOutputSampleBufferDelegate {
    var onCode: ((String) -> Void)?
    var onNoPicture: ((Bool) -> Void)?
    var onPasskeyCode: (() -> Void)?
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
            DispatchQueue.main.async { granted ? self.configure() : self.showDenied(true) }
        }
    }

    func stop() { sessionQueue.async { self.session.stopRunning() } }

    private func configure() {
        guard let device = AVCaptureDevice.default(for: .video),
              let input = try? AVCaptureDeviceInput(device: device), session.canAddInput(input) else {
            showDenied(false)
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

    private func showDenied(_ notAllowed: Bool) {
        stop()
        onNoPicture?(notAllowed)
    }

    /// The Camera page of System Settings, where Vulti can be allowed.
    static func openCameraSettings() {
        if let url = URL(string: "x-apple.systempreferences:com.apple.preference.security?Privacy_Camera") {
            NSWorkspace.shared.open(url)
        }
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
        if PasskeyCode.matches(code) {
            DispatchQueue.main.async { self.onPasskeyCode?() }
            return
        }
        delivered = true
        sessionQueue.async { self.session.stopRunning() }
        DispatchQueue.main.async {
            NSHapticFeedbackManager.defaultPerformer.perform(.generic, performanceTime: .now)
            self.onCode?(code)
        }
    }
}
