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
import UIKit

/// The system camera. The photo is handed back in memory and never saved to
/// the photo library.
struct CameraView: UIViewControllerRepresentable {
    static var available: Bool { UIImagePickerController.isSourceTypeAvailable(.camera) }
    let done: (Data?) -> Void

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let c = UIImagePickerController()
        c.sourceType = .camera
        c.cameraCaptureMode = .photo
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
#endif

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
