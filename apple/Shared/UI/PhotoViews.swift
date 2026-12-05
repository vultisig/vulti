// Photos as file entries (docs/APP-UI.md "Photos"): + Take Photo (iPhone
// camera), + Choose from Photos (the system photo picker, several at once),
// and on the Mac File > Import from iPhone (Continuity Camera). Everything
// arrives in memory and goes through `Photos.clean` before it is sealed;
// nothing is saved to the photo library or written to a cache by Vulti.
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

/// The most photos one pick takes.
let photoPickLimit = 20

/// The photo picker and the camera, opened from the + menu.
struct PhotoSources: ViewModifier {
    @ObservedObject var model: AppModel
    @Binding var choosing: Bool
    @Binding var taking: Bool
    @State private var items: [PhotosPickerItem] = []

    func body(content: Content) -> some View {
        content
            // The picker runs outside the app and needs no photo-library
            // permission; only what the user picks reaches Vulti.
            .photosPicker(isPresented: $choosing, selection: $items, maxSelectionCount: photoPickLimit,
                          matching: .images, preferredItemEncoding: .current)
            .onChange(of: items) { _, picked in
                guard !picked.isEmpty else { return }
                items = []
                Task {
                    var photos: [Data] = []
                    for item in picked {
                        // Into memory: the picker's own copy is not ours to keep.
                        if let d = try? await item.loadTransferable(type: Data.self) { photos.append(d) }
                    }
                    if photos.count < picked.count {
                        model.error = picked.count - photos.count == 1 ? "1 photo could not be read"
                            : "\(picked.count - photos.count) photos could not be read"
                    }
                    await model.addPhotos(photos)
                }
            }
            #if os(iOS)
            .fullScreenCover(isPresented: $taking) {
                CameraView { data in
                    taking = false
                    if let data { Task { await model.addPhotos([data]) } }
                }
                .ignoresSafeArea()
            }
            #endif
            #if os(macOS)
            // File > Import from iPhone or iPad (Continuity Camera): a photo
            // taken on the iPhone arrives here, in memory.
            .importsItemProviders([.image]) { providers in
                guard model.device != nil else { return false }
                Task {
                    var photos: [Data] = []
                    for p in providers {
                        if let d = await Self.load(p) { photos.append(d) }
                    }
                    await model.addPhotos(photos)
                }
                return true
            }
            #endif
    }

    #if os(macOS)
    private static func load(_ p: NSItemProvider) async -> Data? {
        await withCheckedContinuation { c in
            p.loadDataRepresentation(forTypeIdentifier: UTType.image.identifier) { data, _ in c.resume(returning: data) }
        }
    }
    #endif
}

#if os(iOS)
import AVFoundation
import UIKit

/// The system camera (Take Photo, then Use Photo), or with `library` the
/// photo library picker (Scan card and Scan ID where there is no camera).
/// The photo is handed back in memory and never saved to the photo library.
struct CameraView: UIViewControllerRepresentable {
    static var available: Bool { UIImagePickerController.isSourceTypeAvailable(.camera) }
    var library = false
    let done: (Data?) -> Void

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let c = UIImagePickerController()
        if library {
            c.sourceType = .photoLibrary
        } else {
            c.sourceType = .camera
            c.cameraCaptureMode = .photo
        }
        c.delegate = context.coordinator
        return c
    }

    func updateUIViewController(_ controller: UIImagePickerController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(done) }

    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let done: (Data?) -> Void
        init(_ done: @escaping (Data?) -> Void) { self.done = done }

        func imagePickerController(_ picker: UIImagePickerController,
                                   didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            // The image only: `info[.mediaMetadata]` (EXIF, and GPS if any) is
            // left behind, and `Photos.clean` re-encodes it anyway.
            let image = info[.originalImage] as? UIImage
            done(image?.jpegData(compressionQuality: 1))
        }

        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { done(nil) }
    }
}

/// Scan card and Scan ID on iPhone: the camera with frames in the
/// document's shape (docs/APP-UI.md), the rest dimmed; each photo is cut to
/// its frame (`ScanFrame`) and handed back in memory. Scan card: one card
/// frame and a shutter. Scan ID: "ID card", a Front and a Back frame, each
/// with Take (then the photo and a trash to clear it), and Done; or
/// "Passport", one photo-page frame and a shutter.
/// No camera access: the photo library picker, as where there is no camera.
struct ScanCamera: View {
    /// What was taken: a card's or a passport's photo is the front.
    struct Shots {
        var front: Data?
        var back: Data?
    }

    /// Scan ID (else Scan card).
    let id: Bool
    let done: (Shots?) -> Void
    @StateObject private var camera = ScanCameraModel()
    @State private var passport = false
    /// The ID card's sides taken: the cut photo and its picture for the frame.
    @State private var taken: [Int: (data: Data, image: CGImage)] = [:]

    private var shape: ScanFrame.Shape { !id ? .card : passport ? .passport : .idCard }
    private var sides: [String] { shape.sides }

    var body: some View {
        Group {
            if camera.state == .denied {
                CameraView(library: true) { data in done(data.map { Shots(front: $0) }) }.ignoresSafeArea()
            } else {
                VStack(spacing: 12) {
                    if id {
                        Picker("Document", selection: $passport) {
                            Text("ID card").tag(false)
                            Text("Passport").tag(true)
                        }
                        .pickerStyle(.segmented)
                        .padding(.horizontal, 24)
                    }
                    if shape != .idCard { hint }
                    ScanPreview(session: camera.session, shape: shape,
                                stills: sides.indices.map { shape == .idCard ? taken[$0]?.image : nil }) { camera.preview = $0 }
                        .overlay { if shape == .idCard { sideControls } }
                    if shape == .idCard { doneBar } else { shutter }
                }
                .padding(.top, 12)
                .padding(.bottom, 8)
                .background(Color.black.ignoresSafeArea())
            }
        }
        .environment(\.colorScheme, .dark)
        .onAppear { camera.start() }
        .onDisappear { camera.stop() }
    }

    /// Scan card and Passport: Cancel and the shutter.
    private var shutter: some View {
        HStack {
            Button("Cancel") { done(nil) }
                .frame(maxWidth: .infinity, alignment: .leading)
            Button("Take Photo") {
                camera.capture(frame: 0) { data, _ in if let data { done(Shots(front: data)) } }
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(camera.state != .running)
            Color.clear.frame(maxWidth: .infinity, maxHeight: 1)
        }
        .foregroundStyle(.white)
        .padding(.horizontal, 24)
    }

    private var hint: some View {
        Text(shape.hint)
            .font(.callout)
            .foregroundStyle(.white)
            .multilineTextAlignment(.center)
            .padding(.horizontal, 24)
    }

    /// ID card, over the preview (its frames as `ScanPreviewView` lays them
    /// out): Take centred in an empty side's frame, the trash at a taken
    /// side's bottom-right to clear it, and the hint under the back.
    private var sideControls: some View {
        GeometryReader { geo in
            let frames = ScanFrame.rects(in: geo.size, shape: .idCard)
            ForEach(frames.indices, id: \.self) { i in
                let f = frames[i], side = sides[i].lowercased()
                if taken[i] == nil {
                    Button("Take") {
                        camera.capture(frame: i) { data, image in
                            if let data, let image { taken[i] = (data, image) }
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(camera.state != .running)
                    .accessibilityLabel("Take \(side)")
                    .position(x: f.midX, y: f.midY)
                } else {
                    Button { taken[i] = nil } label: {
                        Image(systemName: "trash")
                            .font(.system(size: 15, weight: .semibold))
                            .foregroundStyle(.white)
                            .frame(width: 34, height: 34)
                            .background(Circle().fill(.black.opacity(0.6)))
                    }
                    .accessibilityLabel("Remove \(side)")
                    .position(x: f.maxX - 8 - 17, y: f.maxY - 8 - 17)
                }
            }
            if let back = frames.last {
                hint.frame(width: geo.size.width).position(x: geo.size.width / 2, y: back.maxY + 24)
            }
        }
    }

    /// ID card: Cancel, and Done once a side is taken.
    private var doneBar: some View {
        HStack {
            Button("Cancel") { done(nil) }
                .frame(maxWidth: .infinity, alignment: .leading)
            Button("Done") { done(Shots(front: taken[0]?.data, back: taken[1]?.data)) }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(taken.isEmpty || camera.state == .capturing)
            Color.clear.frame(maxWidth: .infinity, maxHeight: 1)
        }
        .foregroundStyle(.white)
        .padding(.horizontal, 24)
    }
}

/// The scan camera's session and its still photos, one at a time.
@MainActor
final class ScanCameraModel: NSObject, ObservableObject {
    enum State { case starting, running, capturing, denied }
    @Published var state = State.starting
    let session = AVCaptureSession()
    weak var preview: ScanPreviewView?
    private let output = AVCapturePhotoOutput()
    private let queue = DispatchQueue(label: "vulti.scan-camera")
    private var configured = false
    private var pending: (rect: CGRect, done: (Data?, CGImage?) -> Void)?
    /// The upright photo is the sensor's image turned this far clockwise (portrait).
    private static let turn = 90

    func start() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized: configure()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { ok in
                Task { @MainActor in
                    if ok { self.configure() } else { self.state = .denied }
                }
            }
        default: state = .denied
        }
    }

    func stop() {
        let s = session
        queue.async { s.stopRunning() }
    }

    private func configure() {
        guard !configured else { return }
        guard let device = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back),
              let input = try? AVCaptureDeviceInput(device: device) else { state = .denied; return }
        session.beginConfiguration()
        session.sessionPreset = .photo
        guard session.canAddInput(input), session.canAddOutput(output) else {
            session.commitConfiguration()
            state = .denied
            return
        }
        session.addInput(input)
        session.addOutput(output)
        output.maxPhotoQualityPrioritization = .quality
        if let c = output.connection(with: .video), c.isVideoRotationAngleSupported(CGFloat(Self.turn)) {
            c.videoRotationAngle = CGFloat(Self.turn)
        }
        session.commitConfiguration()
        configured = true
        let s = session
        queue.async {
            s.startRunning()
            Task { @MainActor in self.state = .running }
        }
    }

    /// A photo cut to the preview's frame `frame` (its rect on the sensor,
    /// from where the frame is on the preview): the JPEG and its picture;
    /// if the cut fails, the whole photo. Nil: no photo.
    func capture(frame i: Int, done: @escaping (Data?, CGImage?) -> Void) {
        guard state == .running, let view = preview, view.frames.indices.contains(i) else { return }
        pending = (view.previewLayer.metadataOutputRectConverted(fromLayerRect: view.frames[i]), done)
        state = .capturing
        let settings = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.jpeg])
        settings.photoQualityPrioritization = .quality
        output.capturePhoto(with: settings, delegate: self)
    }

    fileprivate func captured(_ data: Data?) {
        guard let p = pending else { return }
        pending = nil
        guard let data else { state = .running; p.done(nil, nil); return }
        let rect = p.rect, turn = Self.turn
        Task {
            let shot = await Task.detached { () -> (Data, CGImage?) in
                let d = ScanFrame.cropped(data, sensorRect: rect, turnedClockwise: turn) ?? data
                return (d, UIImage(data: d)?.cgImage)
            }.value
            state = .running
            p.done(shot.0, shot.1)
        }
    }
}

extension ScanCameraModel: AVCapturePhotoCaptureDelegate {
    nonisolated func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto,
                                 error: Error?) {
        let data = error == nil ? photo.fileDataRepresentation() : nil
        Task { @MainActor in self.captured(data) }
    }
}

/// The camera's picture filling the view, the frames outlined and labelled,
/// the rest dimmed; a side already taken shows its photo in its frame.
struct ScanPreview: UIViewRepresentable {
    let session: AVCaptureSession
    let shape: ScanFrame.Shape
    let stills: [CGImage?]
    let ready: (ScanPreviewView) -> Void

    func makeUIView(context: Context) -> ScanPreviewView {
        let v = ScanPreviewView()
        v.previewLayer.session = session
        v.previewLayer.videoGravity = .resizeAspectFill
        update(v)
        ready(v)
        return v
    }

    func updateUIView(_ v: ScanPreviewView, context: Context) { update(v) }

    private func update(_ v: ScanPreviewView) {
        v.shape = shape
        v.stills = stills
    }
}

final class ScanPreviewView: UIView {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
    var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }
    var shape = ScanFrame.Shape.card { didSet { if shape != oldValue { setNeedsLayout() } } }
    var stills: [CGImage?] = [] { didSet { setNeedsLayout() } }
    /// The frames, in this view's (and the preview layer's) coordinates.
    private(set) var frames: [CGRect] = []
    private let dim = CAShapeLayer()
    private let outline = CAShapeLayer()
    private var shown: [CALayer] = []
    private var names: [UILabel] = []
    private static let corner: CGFloat = 14

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        clipsToBounds = true
        dim.fillRule = .evenOdd
        dim.fillColor = UIColor.black.withAlphaComponent(0.55).cgColor
        outline.fillColor = nil
        outline.strokeColor = UIColor.white.cgColor
        outline.lineWidth = 3
        layer.addSublayer(dim)
        layer.addSublayer(outline)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func layoutSubviews() {
        super.layoutSubviews()
        frames = ScanFrame.rects(in: bounds.size, shape: shape)
        let holes = UIBezierPath()
        for f in frames { holes.append(UIBezierPath(roundedRect: f, cornerRadius: Self.corner)) }
        let path = UIBezierPath(rect: bounds)
        path.append(holes)
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        dim.frame = bounds
        dim.path = path.cgPath
        outline.frame = bounds
        outline.path = holes.cgPath
        shown.forEach { $0.removeFromSuperlayer() }
        shown = frames.indices.compactMap { i in
            guard i < stills.count, let image = stills[i] else { return nil }
            let l = CALayer()
            l.frame = frames[i]
            l.contents = image
            l.contentsGravity = .resizeAspectFill
            l.cornerRadius = Self.corner
            l.masksToBounds = true
            layer.insertSublayer(l, below: outline)
            return l
        }
        CATransaction.commit()
        names.forEach { $0.removeFromSuperview() }
        names = zip(frames, shape.sides).filter { !$0.1.isEmpty }.map { f, text in
            let l = UILabel()
            l.text = text
            l.font = .preferredFont(forTextStyle: .subheadline)
            l.textColor = .white
            l.sizeToFit()
            // Just above the frame's top-left.
            l.frame.origin = CGPoint(x: f.minX + 4, y: f.minY - l.bounds.height - 4)
            addSubview(l)
            return l
        }
        if let c = previewLayer.connection, c.isVideoRotationAngleSupported(90) { c.videoRotationAngle = 90 }
    }
}
#endif

/// A card's or ID's photos, one at a time, decrypted into memory: swipe
/// (iPhone; pinch or double-tap to zoom) or the arrows and arrow keys (Mac)
/// between them in order; "1 of 2", and Front / Back when there are two
/// (front then back, as scanned). Done or Esc closes it.
struct PhotoGallery: View {
    struct Start: Identifiable {
        let index: Int
        var id: Int { index }
    }

    @ObservedObject var model: AppModel
    let photos: [Entry]
    @State private var index: Int
    @Environment(\.dismiss) private var dismiss

    init(model: AppModel, photos: [Entry], start: Int) {
        self.model = model
        self.photos = photos
        _index = State(initialValue: min(max(start, 0), max(photos.count - 1, 0)))
    }

    private var caption: String {
        let n = "\(index + 1) of \(photos.count)"
        guard photos.count == 2 else { return n }
        return "\(index == 0 ? "Front" : "Back") · \(n)"
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Button("Done") { dismiss() }
                    .keyboardShortcut(.cancelAction)
                    .fontWeight(.semibold)
                Spacer()
                Text(caption).font(.subheadline).monospacedDigit()
                Spacer()
                Text("Done").fontWeight(.semibold).hidden()
            }
            .foregroundStyle(.white)
            .padding(.horizontal, 20)
            .padding(.vertical, 12)
            pages
        }
        .background(Color.black.ignoresSafeArea())
        .environment(\.colorScheme, .dark)
        #if os(macOS)
        .frame(minWidth: 720, minHeight: 560)
        .focusable()
        .focusEffectDisabled()
        .onKeyPress(.leftArrow) { step(-1); return .handled }
        .onKeyPress(.rightArrow) { step(1); return .handled }
        #endif
    }

    private func step(_ by: Int) {
        let next = index + by
        if photos.indices.contains(next) { withAnimation { index = next } }
    }

    #if os(iOS)
    private var pages: some View {
        TabView(selection: $index) {
            ForEach(photos.indices, id: \.self) { i in
                GalleryPage(model: model, entry: photos[i], zooms: true).tag(i)
            }
        }
        .tabViewStyle(.page(indexDisplayMode: .never))
    }
    #else
    private var pages: some View {
        HStack(spacing: 8) {
            arrow("chevron.left", "Previous photo", by: -1)
            ZStack {
                if photos.indices.contains(index) {
                    GalleryPage(model: model, entry: photos[index], zooms: false).id(photos[index].id)
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            arrow("chevron.right", "Next photo", by: 1)
        }
        .padding(.horizontal, 8)
        .padding(.bottom, 12)
    }

    private func arrow(_ symbol: String, _ label: String, by: Int) -> some View {
        Button { step(by) } label: {
            Image(systemName: symbol).font(.title2.weight(.semibold)).frame(width: 44, height: 44)
        }
        .buttonStyle(.borderless)
        .foregroundStyle(.white)
        .disabled(!photos.indices.contains(index + by))
        .opacity(photos.count > 1 ? 1 : 0)
        .accessibilityLabel(label)
    }
    #endif
}

/// One photo of the gallery, fitted to the screen.
private struct GalleryPage: View {
    @ObservedObject var model: AppModel
    let entry: Entry
    /// Pinch and double-tap zoom, drag when zoomed (iPhone).
    let zooms: Bool
    @State private var image: Image?
    @State private var failed = false
    @State private var scale: CGFloat = 1
    @State private var pinch: CGFloat = 1
    @State private var offset: CGSize = .zero
    @State private var drag: CGSize = .zero

    var body: some View {
        Group {
            if let image {
                if zooms { zoomable(image) } else { image.resizable().scaledToFit() }
            } else if failed {
                Text("The photo could not be opened").foregroundStyle(.secondary)
            } else {
                ProgressView()
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .accessibilityLabel(entry.file?.label ?? "Photo")
        .task(id: entry.file?.blob) {
            guard let data = await model.imageData(entry), let decoded = Self.decode(data) else { failed = true; return }
            image = decoded
        }
    }

    private func zoomable(_ image: Image) -> some View {
        let zoomed = scale * pinch > 1.01
        return image.resizable().scaledToFit()
            .scaleEffect(scale * pinch)
            .offset(x: offset.width + drag.width, y: offset.height + drag.height)
            .gesture(MagnifyGesture()
                .onChanged { pinch = $0.magnification }
                .onEnded { _ in
                    scale = min(max(scale * pinch, 1), 5)
                    pinch = 1
                    if scale <= 1.01 { scale = 1; offset = .zero }
                })
            // Only when zoomed, so a swipe still turns the page.
            .simultaneousGesture(zoomed ? DragGesture()
                .onChanged { drag = $0.translation }
                .onEnded { _ in
                    offset.width += drag.width
                    offset.height += drag.height
                    drag = .zero
                } : nil)
            .onTapGesture(count: 2) {
                withAnimation {
                    if zoomed { scale = 1; offset = .zero } else { scale = 2.5 }
                }
            }
            .onDisappear { scale = 1; pinch = 1; offset = .zero }
    }

    private static func decode(_ data: Data) -> Image? {
        #if os(macOS)
        NSImage(data: data).map { Image(nsImage: $0) }
        #else
        UIImage(data: data).map { Image(uiImage: $0) }
        #endif
    }
}

/// A photo entry's picture in its detail, decrypted into memory.
struct PhotoImage: View {
    @ObservedObject var model: AppModel
    let entry: Entry
    @State private var image: Image?

    var body: some View {
        Group {
            if let image {
                image.resizable().scaledToFit().frame(maxWidth: .infinity, maxHeight: 360)
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .accessibilityLabel(entry.file?.label ?? "Photo")
            }
        }
        .task(id: entry.file?.blob) {
            guard let data = await model.imageData(entry) else { image = nil; return }
            image = Self.decode(data)
        }
        // Locking leaves the vault screens, and the picture goes with them.
    }

    private static func decode(_ data: Data) -> Image? {
        #if os(macOS)
        NSImage(data: data).map { Image(nsImage: $0) }
        #else
        UIImage(data: data).map { Image(uiImage: $0) }
        #endif
    }
}
