// Cards, IDs, Wi-Fi networks, secure notes and SSH keys in the unlocked
// vault (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"): the add /
// edit form and the detail, both built from the core's kinds.
import SwiftUI
import Vision
#if os(iOS)
import AVFoundation
import VisionKit
#else
import AppKit
import UniformTypeIdentifiers
#endif

extension ItemKind: Identifiable {
    public var id: String { kind }
}

enum ItemLook {
    /// The row's and the + menu's symbol for an item kind.
    static func symbol(_ kind: String) -> String {
        switch kind {
        case "card": "creditcard"
        case "identity": "person.text.rectangle"
        case "wifi": "wifi"
        case "note": "note.text"
        case "ssh": "key.horizontal"
        default: "square.text.square"
        }
    }

    /// The row's second line: the kind's name ("Card"), or "Item".
    static func subtitle(_ item: Item) -> String { Items.kind(item.kind)?.name ?? "Item" }

    /// Card numbers, CVV and PIN are typed on the number pad.
    static func digits(_ kind: String, _ key: String) -> Bool {
        kind == "card" && ["number", "cvv", "pin"].contains(key)
    }
}

/// Add (from + with a kind) and Edit (from the detail).
struct ItemForm: View {
    @ObservedObject var model: AppModel
    let kind: ItemKind
    let editing: Entry?
    /// From the locked home's +: a new item, saved into the vault's inbox
    /// (one user check) and joining the vault at the next unlock.
    var locked = false
    /// Called with the new entry's id after an add.
    var saved: (String) -> Void = { _ in }
    @Environment(\.dismiss) private var dismiss
    @State private var title = ""
    @State private var values: [String: String] = [:]
    @State private var notes = ""
    @State private var revealed: Set<String> = []
    @State private var saving = false
    /// Scan card: the camera (iPhone) is up.
    @State private var scanning = false
    /// Scan on a Wi-Fi network: the camera is up.
    @State private var scanningWifi = false
    /// After a scan: what to do next, or that it could not be read.
    @State private var scanNote: String?

    private var isNote: Bool { kind.kind == "note" }

    var body: some View {
        NavigationStack {
            Form { Group {
                if kind.kind == "card", CardReader.available {
                    Section {
                        Button(action: scanCard) { Label("Scan card", systemImage: "camera") }.vultiLink()
                    } footer: {
                        if let scanNote { Text(scanNote) }
                    }
                }
                if kind.kind == "wifi" {
                    Section {
                        Button { scanNote = nil; scanningWifi = true } label: { Label("Scan", systemImage: "qrcode.viewfinder") }.vultiLink()
                    } footer: {
                        Text(scanNote ?? "The code another phone shows to share its Wi-Fi, or the one on a router.")
                    }
                }
                TextField(isNote ? "Title" : "Name", text: $title)
                if !kind.fields.isEmpty {
                    Section { ForEach(kind.fields, id: \.key) { fieldRow($0) } }
                }
                if isNote {
                    TextField("Text", text: $notes, axis: .vertical).lineLimit(6...20)
                } else {
                    TextField("Notes", text: $notes, axis: .vertical).lineLimit(3...6)
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle(editing == nil ? kind.name : "Edit \(kind.name)")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() }.vultiAction() }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save", action: save)
                        .disabled(saving || !Items.canSave(title: title, fields: values, notes: notes))
                        .vultiAction()
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 360)
        .sheet(isPresented: $scanningWifi) { WifiScanSheet(done: scannedWifi).vultiTheme() }
        #else
        .fullScreenCover(isPresented: $scanning) { CardScannerSheet(done: scanned).vultiTheme() }
        .fullScreenCover(isPresented: $scanningWifi) { WifiScanSheet(done: scannedWifi) }
        #endif
        .onAppear {
            guard let e = editing, let item = e.item else { return }
            title = item.title
            values = item.fields
            notes = e.notes
        }
    }

    private func binding(_ key: String) -> Binding<String> {
        Binding(get: { values[key] ?? "" }, set: { values[key] = $0 })
    }

    @ViewBuilder private func fieldRow(_ f: ItemField) -> some View {
        let shown = !f.secret || revealed.contains(f.key)
        if !f.choices.isEmpty {
            Picker(f.label, selection: binding(f.key)) {
                Text("—").tag("")
                ForEach(f.choices, id: \.self) { Text($0).tag($0) }
            }
            .onAppear { if values[f.key] == nil, let first = f.choices.first { values[f.key] = first } }
        } else if f.multiline {
            if shown || (values[f.key] ?? "").isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    Text(f.label).font(.caption).foregroundStyle(.secondary)
                    TextField(f.hint.isEmpty ? f.label : f.hint, text: binding(f.key), axis: .vertical)
                        .lineLimit(3...12)
                        .font(.body.monospaced())
                        .plainEntry()
                }
            } else {
                LabeledContent(f.label) {
                    Button("Reveal to edit") { revealed.insert(f.key) }.buttonStyle(.borderless).foregroundStyle(Palette.primary)
                }
            }
        } else {
            HStack {
                Group {
                    if shown {
                        TextField(f.label, text: binding(f.key), prompt: Text(f.hint.isEmpty ? f.label : f.hint))
                    } else {
                        SecureField(f.label, text: binding(f.key), prompt: Text(f.hint.isEmpty ? f.label : f.hint))
                    }
                }
                .plainEntry()
                #if os(iOS)
                .keyboardType(ItemLook.digits(kind.kind, f.key) ? .numberPad : .default)
                #endif
                if f.secret {
                    Button { toggle(f.key) } label: { Image(systemName: shown ? "eye.slash" : "eye") }
                        .buttonStyle(.borderless)
                        .accessibilityLabel(shown ? "Hide" : "Reveal")
                }
            }
        }
    }

    /// Scan card: the live camera on iPhone; on the Mac, a photo of the card.
    private func scanCard() {
        #if os(iOS)
        AVCaptureDevice.requestAccess(for: .video) { granted in
            DispatchQueue.main.async {
                if granted && DataScannerViewController.isAvailable { scanning = true } else { scanned(CardScan.Found()) }
            }
        }
        #else
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image]
        panel.message = "Choose a photo of the front of the card"
        panel.prompt = "Scan"
        guard panel.runModal() == .OK, let url = panel.url else { return }
        Task {
            let lines = await Task.detached { CardReader.lines(url: url) }.value
            scanned(CardScan.read(lines))
        }
        #endif
    }

    /// The scan's values into the form for the user to check; nothing is
    /// saved. The CVV is never read: it is on the back. nil: cancelled.
    private func scanned(_ found: CardScan.Found?) {
        guard let found else { return }
        if found.isEmpty {
            scanNote = "Couldn't read the card. Type it in instead."
            return
        }
        for (key, value) in found.fields { values[key] = value }
        if found.number != nil { revealed.insert("number") }
        scanNote = "Check the details, then add the CVV"
    }

    /// Scan on a Wi-Fi network: the code's name, password and security into
    /// the form for the user to check; nothing is saved. Any other code
    /// leaves the form as it was.
    private func scannedWifi(_ text: String) {
        scanningWifi = false
        guard let found = WifiScan.read(text) else {
            scanNote = "That isn't a Wi-Fi code."
            return
        }
        (title, values) = WifiScan.fill(title: title, values: values, with: found)
        scanNote = "Check the details, then save."
    }

    private func toggle(_ key: String) {
        if revealed.contains(key) { revealed.remove(key) } else { revealed.insert(key) }
    }

    private func save() {
        if let e = editing {
            model.save(Items.edited(e, title: title, fields: values, notes: notes))
            dismiss()
            return
        }
        saving = true
        if locked {
            Task {
                let ok = await model.addItemLocked(kind: kind.kind, title: title, fields: values, notes: notes)
                saving = false
                if ok { dismiss() }
            }
            return
        }
        Task {
            let id = await model.addItem(kind: kind.kind, title: title, fields: values, notes: notes)
            saving = false
            if let id {
                dismiss()
                saved(id)
            }
        }
    }
}

/// Text recognition for Scan card, on the device (Vision; VisionKit's live
/// scanner on iPhone). Nothing leaves the device.
enum CardReader {
    /// iPhone: a camera that the live text scanner supports. Mac: a photo.
    @MainActor static var available: Bool {
        #if os(iOS)
        DataScannerViewController.isSupported
        #else
        true
        #endif
    }

    /// The lines of text in a photo, upright as its orientation says.
    static func lines(url: URL) -> [String] {
        let opts = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                    kCGImageSourceThumbnailMaxPixelSize: 3000] as CFDictionary
        guard let src = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(src, 0, opts) else { return [] }
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        request.usesLanguageCorrection = false
        try? VNImageRequestHandler(cgImage: image).perform([request])
        return (request.results ?? []).compactMap { $0.topCandidates(1).first?.string }
    }
}

/// Scan on the Wi-Fi form: the camera reads a join-network code (another
/// phone's Share Wi-Fi, a router's sticker), or a picture of one is chosen
/// (a screenshot). Reports the first code's text, whatever it is.
struct WifiScanSheet: View {
    let done: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    #if os(macOS)
    @State private var choosing = false
    @State private var noCode = false
    #endif

    var body: some View {
        #if os(iOS)
        ZStack(alignment: .bottom) {
            QRScanner(onCode: done).ignoresSafeArea()
            VStack(spacing: 16) {
                Text("Point at the Wi-Fi code")
                    .font(.callout.weight(.medium))
                    .padding(.horizontal, 14).padding(.vertical, 8)
                    .background(.ultraThinMaterial, in: Capsule())
                // Choose image on the left; an equal space on the right keeps Cancel centred.
                HStack(spacing: 8) {
                    GalleryButton(onCode: done)
                    Button("Cancel") { dismiss() }
                        .buttonStyle(SecondaryStyle(filled: true))
                    Color.clear.frame(width: 56, height: 56)
                }
            }
            .padding(.bottom, 40)
        }
        #else
        VStack(spacing: 20) {
            Text("Hold the Wi-Fi code up to the camera").font(.headline)
            Text("Or choose a picture of it, such as a screenshot.").foregroundStyle(.secondary)
            QRScanner(onCode: done)
                .frame(width: 420, height: 315)
                .clipShape(RoundedRectangle(cornerRadius: 12))
            HStack(spacing: 12) {
                Button { choosing = true } label: { Label("Choose image", systemImage: "photo") }
                Button("Cancel", role: .cancel) { dismiss() }.buttonStyle(SecondaryStyle())
            }
        }
        .padding(32)
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.image]) { result in
            guard case .success(let url) = result else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let code = (try? Data(contentsOf: url)).flatMap(AppModel.qrText) { done(code) } else { noCode = true }
        }
        .alert("No code in that image", isPresented: $noCode) { Button("OK") {} }
        #endif
    }
}

#if os(iOS)
/// The live camera for Scan card: reads the front of the card until the
/// number and expiry are found (a moment more for the name), or gives up
/// after a while with what it has.
struct CardScannerSheet: View {
    let done: (CardScan.Found?) -> Void
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            CardTextScanner { found in
                dismiss()
                done(found)
            }
            .ignoresSafeArea(edges: .bottom)
            .overlay(alignment: .bottom) {
                Text("Hold the front of the card in view")
                    .padding(.horizontal, 16).padding(.vertical, 10)
                    .background(.thinMaterial, in: Capsule())
                    .padding(.bottom, 40)
            }
            .navigationTitle("Scan card")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { dismiss(); done(nil) }.vultiAction()
                }
            }
        }
    }
}

private struct CardTextScanner: UIViewControllerRepresentable {
    let finish: (CardScan.Found) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(finish: finish) }

    func makeUIViewController(context: Context) -> DataScannerViewController {
        let vc = DataScannerViewController(recognizedDataTypes: [.text()], qualityLevel: .accurate,
                                           recognizesMultipleItems: true, isHighFrameRateTrackingEnabled: false,
                                           isHighlightingEnabled: true)
        vc.delegate = context.coordinator
        context.coordinator.start(vc)
        return vc
    }

    func updateUIViewController(_ vc: DataScannerViewController, context: Context) {}

    static func dismantleUIViewController(_ vc: DataScannerViewController, coordinator: Coordinator) {
        vc.stopScanning()
        coordinator.finished = true
    }

    @MainActor final class Coordinator: NSObject, DataScannerViewControllerDelegate {
        let finish: (CardScan.Found) -> Void
        var finished = false
        private var found = CardScan.Found()
        private var waiting = false

        init(finish: @escaping (CardScan.Found) -> Void) { self.finish = finish }

        func start(_ vc: DataScannerViewController) {
            DispatchQueue.main.async {
                do { try vc.startScanning() } catch { self.end() }
            }
            // Gives up after a while with what it has (nothing: "Couldn't read").
            DispatchQueue.main.asyncAfter(deadline: .now() + 15) { self.end() }
        }

        func dataScanner(_ s: DataScannerViewController, didAdd added: [RecognizedItem], allItems: [RecognizedItem]) { read(allItems) }
        func dataScanner(_ s: DataScannerViewController, didUpdate updated: [RecognizedItem], allItems: [RecognizedItem]) { read(allItems) }

        /// Each frame's text; what one frame finds is kept for the next.
        private func read(_ items: [RecognizedItem]) {
            let lines = items.compactMap { item -> String? in
                if case .text(let t) = item { return t.transcript }
                return nil
            }
            let now = CardScan.read(lines)
            found.number = found.number ?? now.number
            found.expiry = found.expiry ?? now.expiry
            found.cardholder = found.cardholder ?? now.cardholder
            guard found.number != nil, found.expiry != nil else { return }
            if found.cardholder != nil { return end() }
            // Number and expiry: a moment more for the name, then done.
            guard !waiting else { return }
            waiting = true
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { self.end() }
        }

        private func end() {
            guard !finished else { return }
            finished = true
            finish(found)
        }
    }
}
#endif

struct ItemDetail: View {
    @ObservedObject var model: AppModel
    let entry: Entry
    let item: Item
    @Binding var path: [String]
    @State private var editing = false
    @State private var confirmDelete = false
    @State private var showQR = false
    /// Join: iOS is joining the network.
    @State private var joining = false
    /// After Join: "Joined <name>", or why not.
    @State private var joinNote: String?

    private var kind: ItemKind? { Items.kind(item.kind) }
    private var title: String { Items.title(item) }
    /// A Wi-Fi network's name; Join needs one.
    private var ssid: String { (item.fields["ssid"] ?? "").trimmingCharacters(in: .whitespaces) }
    /// Fields this version does not know: shown masked, since it cannot
    /// tell whether they are secret.
    private var unknown: [(String, String)] {
        let known = Set(kind?.fields.map(\.key) ?? [])
        return item.fields.filter { !known.contains($0.key) && !$0.value.isEmpty }.sorted { $0.key < $1.key }
    }

    var body: some View {
        Form { Group {
            Section {
                Label {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(title).font(.headline)
                        Text(ItemLook.subtitle(item)).font(.caption).foregroundStyle(.secondary)
                    }
                } icon: { Image(systemName: ItemLook.symbol(item.kind)).foregroundStyle(Palette.primary) }
            }
            if let kind, kind.fields.contains(where: { !(item.fields[$0.key] ?? "").isEmpty }) {
                Section {
                    ForEach(kind.fields.filter { !(item.fields[$0.key] ?? "").isEmpty }, id: \.key) { f in
                        ItemValueRow(label: f.label, value: item.fields[f.key] ?? "", secret: f.secret, multiline: f.multiline,
                                     shown: item.kind == "card" && f.key == "number" ? spacedCardNumber(item.fields[f.key] ?? "") : nil)
                    }
                }
            }
            if !unknown.isEmpty {
                Section("Other fields") {
                    ForEach(unknown, id: \.0) { ItemValueRow(label: $0.0, value: $0.1, secret: true, multiline: false) }
                }
            }
            if item.kind == "wifi", wifiQr(item: item) != nil {
                Section {
                    #if os(iOS)
                    if !ssid.isEmpty {
                        Button(action: join) {
                            HStack {
                                Label("Join", systemImage: "wifi")
                                if joining { Spacer(); ProgressView() }
                            }
                        }
                        .disabled(joining)
                        .vultiLink()
                    }
                    #endif
                    Button { showQR = true } label: { Label("Show QR", systemImage: "qrcode") }.vultiLink()
                } footer: {
                    Text(joinNote ?? "Another device joins the network by scanning it with its camera.")
                }
            }
            if !entry.notes.isEmpty {
                Section(item.kind == "note" ? "Text" : "Notes") { Text(entry.notes).textSelection(.enabled) }
            }
            Section {
                Toggle("Show in decoy", isOn: Binding(get: { model.decoyIds.contains(entry.id) },
                                                      set: { model.setDecoy(entry, $0) }))
            } footer: {
                Text("The decoy vault opens when any other vault name is typed.")
            }
            if entry.createdAt > 0 || (model.usedBefore[entry.id] ?? 0) > 0 {
                Section {
                    Text(Dates.addedAndUsed(entry.createdAt, model.usedBefore[entry.id]))
                        .foregroundStyle(.secondary)
                }
            }
            Section {
                Button("Delete", role: .destructive) { confirmDelete = true }.vultiDestructive()
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(title)
        .toolbar {
            if kind != nil {
                ToolbarItem(placement: .primaryAction) { Button("Edit") { editing = true }.vultiAction() }
            }
        }
        .sheet(isPresented: $editing) {
            if let kind { ItemForm(model: model, kind: kind, editing: entry).vultiTheme() }
        }
        .sheet(isPresented: $showQR) { WifiQRSheet(item: item).vultiTheme() }
        .confirmationDialog("Delete \(title)?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                model.delete(entry)
                if !path.isEmpty { path.removeLast() }
            }
        } message: {
            Text("Deletes it from all your devices")
        }
    }
}

#if os(iOS)
extension ItemDetail {
    /// Join: iOS joins the network and remembers it. The Mac has no Join:
    /// macOS shows Wi-Fi names only to apps with Location access.
    fileprivate func join() {
        joining = true
        joinNote = nil
        Task {
            let note = await WifiJoin.join(ssid: item.fields["ssid"] ?? "", password: item.fields["password"] ?? "",
                                           security: item.fields["security"] ?? "WPA")
            joining = false
            joinNote = note
        }
    }
}
#endif

/// One field of an item: masked until revealed when secret, with Copy.
/// A key (several lines) shows in full under its label once revealed.
/// A card number as printed on the card: groups of four, Amex 4-6-5. Display only; copies stay digits.
func spacedCardNumber(_ number: String) -> String {
    let d = Array(number.filter(\.isNumber))
    if d.count == 15, d.starts(with: ["3", "4"]) || d.starts(with: ["3", "7"]) {
        return "\(String(d[0..<4])) \(String(d[4..<10])) \(String(d[10...]))"
    }
    return stride(from: 0, to: d.count, by: 4).map { String(d[$0..<min($0 + 4, d.count)]) }.joined(separator: " ")
}

struct ItemValueRow: View {
    let label: String
    let value: String
    let secret: Bool
    let multiline: Bool
    /// What is shown when visible; copies are always `value`.
    var shown: String? = nil
    @State private var reveal = false

    var body: some View {
        if multiline {
            VStack(alignment: .leading, spacing: 6) {
                HStack {
                    Text(label)
                    Spacer()
                    buttons
                }
                if !secret || reveal {
                    Text(shown ?? value)
                        .font(.caption.monospaced())
                        .textSelection(.enabled)
                        .lineLimit(reveal ? nil : 3)
                        .truncationMode(.middle)
                } else {
                    Text(String(repeating: "•", count: 10)).font(.body.monospaced())
                }
            }
        } else {
            LabeledContent(label) {
                HStack(spacing: 10) {
                    Text(secret && !reveal ? String(repeating: "•", count: 10) : (shown ?? value))
                        .font(secret ? .body.monospaced() : .body)
                        .lineLimit(1)
                        .truncationMode(.middle)
                        .textSelection(.enabled)
                    buttons
                }
            }
        }
    }

    @ViewBuilder private var buttons: some View {
        HStack(spacing: 10) {
            if secret {
                Button { reveal.toggle() } label: { Image(systemName: reveal ? "eye.slash" : "eye") }
                    .buttonStyle(.borderless)
                    .foregroundStyle(Palette.primary)
                    .accessibilityLabel(reveal ? "Hide" : "Reveal")
            }
            Button("Copy") { Clipboard.copy(value, secret: secret) }
                .buttonStyle(.borderless)
                .foregroundStyle(Palette.primary)
                .accessibilityLabel("Copy \(label.lowercased())")
        }
    }
}

/// "Show QR" on a Wi-Fi network: the standard join code, which carries the
/// password in the clear to whoever sees the screen.
struct WifiQRSheet: View {
    let item: Item
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            VStack(spacing: 16) {
                if let text = wifiQr(item: item) { QRImage(text: text) }
                Text(item.fields["ssid"] ?? Items.title(item)).font(.headline)
                Text("Scan with the camera to join").foregroundStyle(.secondary)
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .navigationTitle("Wi-Fi")
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() }.vultiAction() }
            }
        }
        #if os(macOS)
        .frame(minWidth: 380, minHeight: 460)
        #endif
    }
}
