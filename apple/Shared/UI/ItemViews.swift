// Cards, IDs, Wi-Fi networks, secure notes and SSH keys in the unlocked
// vault (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"): the add /
// edit form and the detail, both built from the core's kinds.
import ImageIO
import SwiftUI
#if os(macOS)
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
        case "ssh": "terminal"
        case "secret": "key.horizontal"
        default: "square.text.square"
        }
    }

    /// The row's second line: the kind's name ("Card"), or "Item".
    static func subtitle(_ item: Item) -> String { Items.kind(item.kind).map { say($0.name) } ?? tr("Item") }

    /// Card numbers, CVV and PIN are typed on the number pad.
    static func digits(_ kind: String, _ key: String) -> Bool {
        kind == "card" && ["number", "cvv", "pin"].contains(key)
    }
}

/// The + menu's item kinds: each kind that is its own group. Secret key is
/// one item; its form's tab bar picks Private key, API key or
/// SSH key (SPEC.md 6.16).
struct ItemAddButtons: View {
    var except: Set<String> = []
    /// Just these kinds, in this order.
    var only: [String]? = nil
    let pick: (ItemKind, [String: String]) -> Void

    var body: some View {
        let kinds = Items.kinds.filter { $0.group == $0.kind && !except.contains($0.kind) }
        ForEach(only.map { $0.compactMap { o in kinds.first { $0.kind == o } } } ?? kinds) { k in
            Button(say(k.name), systemImage: ItemLook.symbol(k.kind)) { pick(k, [:]) }
        }
    }
}


/// An item to add: its kind and the fields it starts with (a secret key's type).
struct ItemToAdd: Identifiable {
    let kind: ItemKind
    var preset: [String: String] = [:]
    var id: String { kind.kind + (preset["type"] ?? "") }
}

/// Add (from + with a kind) and Edit (from the detail).
/// A note's Text in the item form (the locked home's Add, a shared note's
/// Edit): Markdown styled as it is typed, with the formatting bar, as on
/// its own page ("Notes" in docs/APP-UI.md): under the text on iPhone,
/// along the top on the Mac. No Picture: a locked save carries no files.
private struct NoteTextBox: View {
    let initial: String
    @Binding var text: String
    @StateObject private var editor = NoteEditorController()
    @Environment(\.openURL) private var openURL

    var body: some View {
        VStack(spacing: 0) {
            #if os(macOS)
            NoteFormatBar(editor: editor).padding(.horizontal, 8).padding(.vertical, 4)
            Divider()
            #endif
            NoteTextView(initial: initial, controller: editor).frame(height: 220)
            #if os(iOS)
            Divider()
            NoteFormatBar(editor: editor).padding(.horizontal, 8).padding(.vertical, 4)
            #endif
        }
        .onAppear {
            editor.changed = { text = $0 }
            editor.open = { openURL($0) }
        }
    }
}

struct ItemForm: View {
    @ObservedObject var model: AppModel
    /// The kind: a new secret key's tab bar can switch it to SSH key.
    @State var kind: ItemKind
    let editing: Entry?
    /// From the locked home's +: a new item, saved into the vault's inbox
    /// (one user check) and joining the vault at the next unlock.
    var locked = false
    /// An Add's first values (a secret key's type, from the + menu).
    var preset: [String: String] = [:]
    /// Called with the new entry's id after an add.
    var saved: (String) -> Void = { _ in }
    /// A member's Edit of a note shared with this device (SPEC.md 6.11):
    /// the form starts from it and Save goes to the owner.
    var sharedNote: FoundLogin? = nil
    @Environment(\.dismiss) private var dismiss
    @State private var title = ""
    @State private var values: [String: String] = [:]
    @State private var notes = ""
    @State private var revealed: Set<String> = []
    @State private var saving = false
    /// "New key on this Mac" made a key on this form: Cancel drops it.
    @State private var madeKey = false
    /// Scan card / Scan ID: the scan camera (iPhone) is up.
    @State private var camera = false
    /// Scan card / Scan ID: the photo is being read.
    @State private var reading = false
    /// Photos the item listed when the form opened and still keeps (entry ids).
    @State private var keptPhotos: [String] = []
    /// Photos taken on this form: in memory until Save; Cancel drops them.
    @State private var newPhotos: [NewPhoto] = []
    /// Photos the item listed that were removed: deleted at Save.
    @State private var removedPhotos: [String] = []
    /// The date field whose picker is showing (its key).
    @State private var openDate: String?
    /// Scan on a Wi-Fi network: the camera is up.
    @State private var scanningWifi = false
    /// After a scan: what to do next, or that it could not be read.
    @State private var scanNote: String?

    private var isNote: Bool { kind.kind == "note" }
    private var isID: Bool { kind.kind == "identity" }
    /// Cards and IDs are scanned from a photo.
    private var scans: Bool { kind.kind == "card" || isID }
    /// The photos are kept on any Add or Edit; a locked Add seals them with the item, joining the vault with it.
    private var keepsPhotos: Bool { ScanPhotos.kept(kind.kind) && (locked ? model.hasMain : model.device != nil) }
    private var photoCount: Int { keptPhotos.count + newPhotos.count }

    struct NewPhoto: Identifiable {
        let id = UUID()
        let data: Data
    }

    var body: some View {
        NavigationStack {
            Form { Group {
                if scans {
                    Section {
                        Button(action: scan) {
                            HStack {
                                Label(isID ? tr("Scan ID") : tr("Scan card"), systemImage: "camera")
                                if reading { Spacer(); ProgressView() }
                            }
                        }
                        .disabled(reading)
                        .vultiLink()
                    } footer: {
                        if let scanNote { Text(scanNote) }
                    }
                    if keepsPhotos && photoCount > 0 {
                        Section(tr("Photos")) { photosRow }
                    }
                }
                if kind.kind == "wifi" {
                    Section {
                        Button { scanNote = nil; scanningWifi = true } label: { Label(tr("Scan"), systemImage: "qrcode.viewfinder") }.vultiLink()
                    } footer: {
                        Text(scanNote ?? tr("The code another phone shows to share its Wi-Fi, or the one on a router."))
                    }
                }
                // A secret key's type: a tab bar, as segments (a new key also offers SSH key).
                if !secretTabs.isEmpty && !signed {
                    Section {
                        Picker(tr("Type"), selection: secretTab) {
                            ForEach(secretTabs, id: \.self) { Text(say($0)).tag($0) }
                        }
                        .pickerStyle(.segmented)
                        .labelsHidden()
                    }
                }
                // A note and a secret key have a title; other items are named from their fields.
                if kind.titled { TextField(tr("Title"), text: $title) }
                if signed {
                    signedKeySection
                } else {
                    #if os(macOS)
                    if kind.kind == "ssh", editing == nil, !locked, model.device != nil {
                        Section {
                            Button(action: newKeyHere) { Label(tr("New key on this Mac"), systemImage: "touchid") }.vultiLink()
                        } footer: {
                            Text(tr("Made in this Mac and never leaves it: Touch ID each time ssh or git uses it. Or paste a key below to keep it in the vault."))
                        }
                    }
                    #endif
                    if kind.kind == "ssh", editing == nil, !locked, model.canCoSign {
                        Section {
                            Button(action: newKeyForTwo) { Label(tr("New key for two devices"), systemImage: "key.horizontal") }.vultiLink()
                        } footer: {
                            Text(tr("No device holds this key: two of your devices sign with it together, and each asks you first."))
                        }
                    } else if kind.kind == "ssh", editing == nil, !locked, model.needsKeyChangeToCoSign {
                        Section {} footer: {
                            Text(tr("To make a key that two devices sign with together, make a new emergency key first (Settings, Backup and export)."))
                        }
                    }
                    if !kind.fields.isEmpty {
                        Section { ForEach(kind.fields, id: \.key) { fieldRow($0) } }
                    }
                }
                if isNote {
                    Section(tr("Text")) {
                        NoteTextBox(initial: sharedNote?.notes ?? editing?.notes ?? "", text: $notes)
                            .listRowInsets(EdgeInsets())
                    }
                } else {
                    TextField(tr("Notes"), text: $notes, axis: .vertical).lineLimit(3...6)
                }
            }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
            .formStyle(.grouped)
            .navigationTitle(editing == nil && sharedNote == nil ? say(kind.name) : tr("Edit {0}", say(kind.name)))
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(tr("Cancel")) {
                        // A key made on this form and not saved is not kept.
                        if madeKey { model.dropSshDeviceKey(values) }
                        dismiss()
                    }.vultiAction()
                }
                ToolbarItem(placement: .confirmationAction) {
                    Button(tr("Save"), action: save)
                        .disabled(saving || !Items.canSave(title: savedTitle, fields: values, notes: notes))
                        .vultiAction()
                }
            }
        }
        #if os(macOS)
        .frame(minWidth: 420, minHeight: 360)
        .sheet(isPresented: $scanningWifi) { WifiScanSheet(done: scannedWifi).vultiTheme() }
        #else
        .fullScreenCover(isPresented: $camera) {
            if CameraView.available {
                // Frames in the document's shape; each photo is cut to its frame.
                ScanCamera(id: isID) { shots in
                    camera = false
                    if let shots, shots.front != nil || shots.back != nil { read(front: shots.front, back: shots.back) }
                }
            } else {
                // No camera (the Simulator): a photo from the library instead.
                CameraView(library: true) { data in
                    camera = false
                    if let data { read(data) }
                }
                .ignoresSafeArea()
            }
        }
        .fullScreenCover(isPresented: $scanningWifi) { WifiScanSheet(done: scannedWifi) }
        #endif
        .onAppear {
            if let n = sharedNote {
                title = n.site
                notes = n.notes
                return
            }
            guard let e = editing, let item = e.item else {
                values = preset
                if values["type"] == nil, let first = kind.types.first { values["type"] = first }
                return
            }
            title = item.title
            // The photos field is not the form's: Save writes it from the Photos row.
            values = item.fields.filter { $0.key != ScanPhotos.field }
            notes = e.notes
            keptPhotos = ScanPhotos.entries(of: e, in: model.contents.entries).map(\.id)
        }
    }

    /// What Save stores as the title: a note's; nothing for any other kind,
    /// which is named from its own fields ("ANZ Visa •• 4242"), so saving
    /// an older item drops the name it was given.
    private var savedTitle: String { kind.titled ? title : "" }

    /// The tab bar's tabs: a secret key's types, and SSH key on a new key or
    /// an SSH key being added (empty for other kinds and an SSH key's Edit).
    private var secretTabs: [String] {
        guard let group = Items.kind(kind.group), !group.types.isEmpty else { return [] }
        if editing != nil { return kind.kind == group.kind ? group.types : [] }
        return group.types + Items.kinds.filter { $0.group == group.kind && $0.kind != group.kind }.map(\.name)
    }

    /// The selected tab; picking SSH key (or back) switches the form's kind
    /// and keeps the title and notes.
    private var secretTab: Binding<String> {
        Binding(
            get: { kind.types.isEmpty ? kind.name : (values["type"] ?? kind.types.first ?? "") },
            set: { t in
                if let member = Items.kinds.first(where: { $0.name == t && $0.group != $0.kind }) {
                    if kind.kind != member.kind { kind = member; values = [:]; revealed = [] }
                } else if let group = Items.kind(kind.group) {
                    if kind.kind != group.kind { kind = group; values = [:]; revealed = [] }
                    values["type"] = t
                }
            })
    }

    /// An SSH key Vulti signs with (docs/SPEC.md 6.31): the vault holds its
    /// public key only, so the form has a name and nothing to paste.
    private var signed: Bool { kind.kind == "ssh" && !(values[sshSignerField()] ?? "").isEmpty }

    /// "New key on this Mac": the key is made at once; Cancel drops it.
    private func newKeyHere() {
        guard let fields = model.newSshDeviceKey() else { return }
        values = fields
        madeKey = true
    }

    /// "New key for two devices": nothing is made on any device but the item.
    private func newKeyForTwo() {
        guard let fields = model.newSshCoSignedKey() else { return }
        values = fields
    }

    /// The key's name: the comment at the end of its public key line.
    private var keyName: Binding<String> {
        Binding(get: {
            (values["public_key"] ?? "").split(separator: " ", maxSplits: 2).dropFirst(2).first.map(String.init) ?? ""
        }, set: { name in
            let parts = (values["public_key"] ?? "").split(separator: " ", maxSplits: 2).prefix(2)
            let comment = name.replacingOccurrences(of: "\n", with: " ")
            values["public_key"] = (parts.map(String.init) + (comment.isEmpty ? [] : [comment])).joined(separator: " ")
        })
    }

    @ViewBuilder private var signedKeySection: some View {
        Section {
            TextField(tr("Name"), text: keyName).plainEntry()
            VStack(alignment: .leading, spacing: 4) {
                Text(tr("Public key")).font(.caption).foregroundStyle(.secondary)
                Text(values["public_key"] ?? "")
                    .font(.caption.monospaced())
                    .textSelection(.enabled)
            }
        } footer: {
            Text(SshKeyText.signer(values, here: model.signsHere(values), mac: model.isMac))
        }
    }

    private func binding(_ key: String) -> Binding<String> {
        Binding(get: { values[key] ?? "" }, set: { values[key] = $0 })
    }

    @ViewBuilder private func fieldRow(_ f: ItemField) -> some View {
        let shown = !f.secret || revealed.contains(f.key)
        if f.date {
            dateRow(f)
        } else if !f.choices.isEmpty {
            Picker(say(f.label), selection: binding(f.key)) {
                Text("—").tag("")
                ForEach(f.choices, id: \.self) { Text(say($0)).tag($0) }
            }
        } else if f.multiline {
            if shown || (values[f.key] ?? "").isEmpty {
                VStack(alignment: .leading, spacing: 4) {
                    Text(say(f.label)).font(.caption).foregroundStyle(.secondary)
                    TextField(say(f.hint.isEmpty ? f.label : f.hint), text: binding(f.key), axis: .vertical)
                        .lineLimit(3...12)
                        .font(.body.monospaced())
                        .plainEntry()
                }
            } else {
                LabeledContent(say(f.label)) {
                    Button(tr("Reveal to edit")) { revealed.insert(f.key) }.buttonStyle(.press).foregroundStyle(Palette.primary)
                }
            }
        } else {
            HStack {
                Group {
                    if shown {
                        TextField(say(f.label), text: binding(f.key), prompt: Text(say(f.hint.isEmpty ? f.label : f.hint)))
                    } else {
                        SecureField(say(f.label), text: binding(f.key), prompt: Text(say(f.hint.isEmpty ? f.label : f.hint)))
                    }
                }
                .plainEntry()
                #if os(iOS)
                .keyboardType(ItemLook.digits(kind.kind, f.key) ? .numberPad : .default)
                #endif
                if f.secret {
                    Button { toggle(f.key) } label: { Image(systemName: shown ? "eye.slash" : "eye") }
                        .buttonStyle(.press)
                        .accessibilityLabel(shown ? tr("Hide") : tr("Reveal"))
                }
            }
        }
    }

    /// A date field: the day as read; tapping it shows the date picker
    /// (starting at the value, else today, which it then fills in), and the
    /// clear button empties it, dates being optional. Stored as YYYY-MM-DD.
    @ViewBuilder private func dateRow(_ f: ItemField) -> some View {
        let value = values[f.key] ?? ""
        let open = openDate == f.key
        HStack {
            Text(say(f.label))
            Spacer()
            Button {
                withAnimation {
                    openDate = open ? nil : f.key
                    if !open && value.isEmpty { values[f.key] = ItemDates.text(Date()) }
                }
            } label: {
                Text(value.isEmpty ? tr("Add date") : ItemDates.readable(value))
                    .foregroundStyle(value.isEmpty ? Color.secondary : (open ? Palette.primary : Color.primary))
            }
            .buttonStyle(.press)
            .accessibilityLabel(value.isEmpty ? tr("Add {0}", Words.inline(say(f.label))) : "\(say(f.label)), \(ItemDates.readable(value))")
            if !value.isEmpty {
                Button {
                    withAnimation { values[f.key] = ""; if open { openDate = nil } }
                } label: { Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary) }
                    .buttonStyle(.press)
                    .accessibilityLabel(tr("Clear {0}", Words.inline(say(f.label))))
            }
        }
        if open {
            DatePicker(say(f.label), selection: Binding(get: { ItemDates.date(values[f.key] ?? "") ?? Date() },
                                                   set: { values[f.key] = ItemDates.text($0) }),
                       displayedComponents: .date)
                .environment(\.calendar, .gregorianHere)
                .labelsHidden()
                #if os(iOS)
                .datePickerStyle(.graphical)
                #else
                .datePickerStyle(.field)
                #endif
        }
    }

    /// The Photos row: each photo kept or taken, with a remove button.
    private var photosRow: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 10) {
                ForEach(keptPhotos, id: \.self) { id in
                    photoTile(ScanThumbnail(model: model, entry: model.contents.entries.first { $0.id == id })) {
                        keptPhotos.removeAll { $0 == id }
                        removedPhotos.append(id)
                    }
                }
                ForEach(newPhotos) { p in
                    photoTile(ScanThumbnail(model: model, data: p.data)) { newPhotos.removeAll { $0.id == p.id } }
                }
            }
            .padding(.vertical, 4)
        }
    }

    private func photoTile(_ thumb: ScanThumbnail, remove: @escaping () -> Void) -> some View {
        thumb
            .overlay(alignment: .topTrailing) {
                Button(action: remove) {
                    Image(systemName: "xmark.circle.fill")
                        .font(.title3)
                        .symbolRenderingMode(.palette)
                        .foregroundStyle(.white, .black.opacity(0.6))
                }
                .buttonStyle(.press)
                .padding(4)
                .accessibilityLabel(tr("Remove photo"))
            }
    }

    /// Scan card / Scan ID: a photo from the scan camera, cut to its frame (iPhone), or a
    /// picture chosen from a file (Mac). Never a live feed.
    private func scan() {
        scanNote = nil
        #if os(iOS)
        camera = true
        #else
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image]
        panel.message = isID ? tr("Choose a photo of the ID: the back of a licence, or a passport's photo page")
            : tr("Choose a photo of the front of the card")
        panel.prompt = tr("Scan")
        guard panel.runModal() == .OK, let url = panel.url else { return }
        guard let data = try? Data(contentsOf: url) else {
            scanNote = isID ? tr("Couldn't read the ID. Type it in instead.") : tr("Couldn't read the card. Type it in instead.")
            return
        }
        read(data)
        #endif
    }

    /// The photo read on the device (Vision; an ID's barcode, then its
    /// machine-readable lines), its values into the form; the photo is kept
    /// on the form (up to 4), read or not; nothing is saved until Save, locked or not.
    private func read(_ data: Data) { read(front: data, back: nil) }

    /// Scan ID's ID card: both sides read (`IdScan.read(front:back:)`) and
    /// kept, front then back. A card's or a passport's photo is the front.
    private func read(front: Data?, back: Data?) {
        let id = isID
        reading = true
        Task {
            let (f, b) = await Task.detached {
                (front.map { ScanReader.read($0, barcodes: id) }, back.map { ScanReader.read($0, barcodes: id) })
            }.value
            reading = false
            for data in [front, back].compactMap({ $0 }) where keepsPhotos && photoCount < ScanPhotos.limit {
                newPhotos.append(NewPhoto(data: data))
            }
            if id { scannedID(IdScan.named(front: f, back: b)) } else { scanned(CardScan.read(f?.lines ?? [])) }
        }
    }

    /// The scan's values into the form for the user to check; nothing is
    /// saved. The CVV is never read: it is on the back.
    private func scanned(_ found: CardScan.Found) {
        if found.isEmpty {
            scanNote = tr("Couldn't read the card. Type it in instead.")
            return
        }
        for (key, value) in found.fields { values[key] = value }
        if found.number != nil { revealed.insert("number") }
        scanNote = tr("Check the details, then add the CVV")
    }

    /// Scan ID: what was read replaces those fields; the rest stays.
    private func scannedID(_ found: (fields: [String: String], title: String)?) {
        guard let found else {
            scanNote = tr("Couldn't read the ID. Type it in instead.")
            return
        }
        for (key, value) in found.fields { values[key] = value }
        scanNote = tr("Check the details")
    }

    /// Scan on a Wi-Fi network: the code's name, password and security into
    /// the form for the user to check; nothing is saved. Any other code
    /// leaves the form as it was.
    private func scannedWifi(_ text: String) {
        scanningWifi = false
        guard let found = WifiScan.read(text) else {
            scanNote = tr("That isn't a Wi-Fi code.")
            return
        }
        (title, values) = WifiScan.fill(title: title, values: values, with: found)
        scanNote = tr("Check the details, then save.")
    }

    private func toggle(_ key: String) {
        if revealed.contains(key) { revealed.remove(key) } else { revealed.insert(key) }
    }

    private func save() {
        if let n = sharedNote {
            saving = true
            Task {
                let ok = await model.editSharedNoteLocked(n, title: title, text: notes)
                saving = false
                if ok { dismiss() }
            }
            return
        }
        if let e = editing {
            let edited = Items.edited(e, title: savedTitle, fields: values, notes: notes)
            guard ScanPhotos.kept(kind.kind) else {
                model.save(edited)
                dismiss()
                return
            }
            saving = true
            Task {
                let ok = await model.saveItem(ScanPhotos.with(edited, photos: keptPhotos), photos: newPhotos.map(\.data),
                                              removing: removedPhotos)
                saving = false
                if ok { dismiss() }
            }
            return
        }
        saving = true
        if locked {
            Task {
                let ok = await model.addItemLocked(kind: kind.kind, title: savedTitle, fields: values, notes: notes,
                                                   photos: keepsPhotos ? newPhotos.map(\.data) : [])
                saving = false
                if ok { dismiss() }
            }
            return
        }
        if keepsPhotos && !newPhotos.isEmpty {
            let entry = Items.new(kind: kind.kind, title: savedTitle, fields: values, notes: notes)
            Task {
                let ok = await model.saveItem(entry, photos: newPhotos.map(\.data), removing: [])
                saving = false
                if ok {
                    dismiss()
                    saved(entry.id)
                }
            }
            return
        }
        Task {
            let id = await model.addItem(kind: kind.kind, title: savedTitle, fields: values, notes: notes)
            saving = false
            if let id {
                dismiss()
                saved(id)
            }
        }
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
                Text(tr("Point at the Wi-Fi code"))
                    .font(.callout.weight(.medium))
                    .padding(.horizontal, 14).padding(.vertical, 8)
                    .background(.ultraThinMaterial, in: Capsule())
                // Choose image on the left; an equal space on the right keeps Cancel centred.
                HStack(spacing: 8) {
                    GalleryButton(onCode: done)
                    Button(tr("Cancel")) { dismiss() }
                        .buttonStyle(SecondaryStyle(filled: true))
                    Color.clear.frame(width: 56, height: 56)
                }
            }
            .padding(.bottom, 40)
        }
        #else
        VStack(spacing: 20) {
            Text(tr("Hold the Wi-Fi code up to the camera")).font(.headline)
            Text(tr("Or choose a picture of it, such as a screenshot.")).foregroundStyle(.secondary)
            QRScanner(onCode: done)
                .frame(width: 420, height: 315)
                .clipShape(RoundedRectangle(cornerRadius: 12))
            HStack(spacing: 12) {
                Button { choosing = true } label: { Label(tr("Choose image"), systemImage: "photo") }
                Button(tr("Cancel"), role: .cancel) { dismiss() }.buttonStyle(SecondaryStyle())
            }
        }
        .padding(32)
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.image]) { result in
            guard case .success(let url) = result else { return }
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            if let code = (try? Data(contentsOf: url)).flatMap(AppModel.qrText) { done(code) } else { noCode = true }
        }
        .alert(tr("No code in that image"), isPresented: $noCode) { Button(tr("OK")) {} }
        #endif
    }
}

/// What the apps say about an SSH key Vulti signs with.
enum SshKeyText {
    /// Who signs with the key whose item has `fields`. `here`: its key is
    /// in this device; `mac`: this device is a Mac.
    static func signer(_ fields: [String: String], here: Bool, mac: Bool) -> String {
        if fields[sshSignerField()] == sshSignerTwo() {
            return tr("Signs with two of your devices together. No device holds the whole key.")
        }
        if here {
            return mac ? tr("The key is in this Mac and never leaves it. Touch ID each time ssh or git uses it.")
                       : tr("The key is in this device and never leaves it.")
        }
        return tr("The key is in another of your devices and never leaves it. Only that device signs with it.")
    }
}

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
    /// The photo gallery is open, at this photo.
    @State private var gallery: PhotoGallery.Start?

    private var kind: ItemKind? { Items.kind(item.kind) }
    private var title: String { Items.called(item) }
    /// A Wi-Fi network's name; Join needs one.
    private var ssid: String { (item.fields["ssid"] ?? "").trimmingCharacters(in: .whitespaces) }
    /// Fields this version does not know: shown masked, since it cannot
    /// tell whether they are secret.
    private var unknown: [(String, String)] {
        // A secret key's type (picked from +) names it; it is not a row.
        let known = Set(kind?.fields.map(\.key) ?? []).union([ScanPhotos.field, sshSignerField(), sshKeyIdField()])
            .union(kind?.types.isEmpty == false ? ["type"] : [])
        return item.fields.filter { !known.contains($0.key) && !$0.value.isEmpty }.sorted { $0.key < $1.key }
    }
    /// An SSH key Vulti signs with: the vault holds its public key only.
    private var signedKey: Bool { item.kind == "ssh" && !(item.fields[sshSignerField()] ?? "").isEmpty }
    /// Its key is in this device: deleting the item deletes the key for good.
    private var keyHere: Bool { signedKey && model.signsHere(item.fields) }
    /// A card's or ID's photos still in the vault.
    private var photos: [Entry] {
        ScanPhotos.kept(item.kind) ? ScanPhotos.entries(of: entry, in: model.contents.entries) : []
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
                        let v = item.fields[f.key] ?? ""
                        ItemValueRow(label: say(f.label), value: v, secret: f.secret, multiline: f.multiline,
                                     shown: f.date ? ItemDates.readable(v) : f.choices.contains(v) ? say(v)
                                         : item.kind == "card" && f.key == "number" ? spacedCardNumber(v) : nil)
                    }
                } footer: {
                    if signedKey { Text(SshKeyText.signer(item.fields, here: model.signsHere(item.fields), mac: model.isMac)) }
                }
            }
            if !photos.isEmpty {
                Section(tr("Photos")) {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 10) {
                            ForEach(Array(photos.enumerated()), id: \.element.id) { i, p in
                                // Opens the item's photos in a gallery, at this one.
                                Button { gallery = PhotoGallery.Start(index: i) } label: { ScanThumbnail(model: model, entry: p) }
                                    .buttonStyle(.press)
                                    .accessibilityLabel(p.file?.label ?? tr("Photo"))
                            }
                        }
                        .padding(.vertical, 4)
                    }
                }
            }
            if !unknown.isEmpty {
                Section(tr("Other fields")) {
                    ForEach(unknown, id: \.0) { ItemValueRow(label: $0.0, value: $0.1, secret: true, multiline: false) }
                }
            }
            if item.kind == "wifi", wifiQr(item: item) != nil {
                Section {
                    #if os(iOS)
                    if !ssid.isEmpty {
                        Button(action: join) {
                            HStack {
                                Label(tr("Join"), systemImage: "wifi")
                                if joining { Spacer(); ProgressView() }
                            }
                        }
                        .disabled(joining)
                        .vultiLink()
                    }
                    #endif
                    Button { showQR = true } label: { Label(tr("Show QR"), systemImage: "qrcode") }.vultiLink()
                } footer: {
                    Text(joinNote ?? tr("Another device joins the network by scanning it with its camera."))
                }
            }
            if !entry.notes.isEmpty {
                Section(item.kind == "note" ? tr("Text") : tr("Notes")) { Text(entry.notes).textSelection(.enabled) }
            }
            // As on a login; the item's photos are never shared with it.
            if model.canShare(entry) { SharedSwitch(model: model, entry: entry) }
            Section {
                Toggle(tr("Show in decoy"), isOn: Binding(get: { model.decoyIds.contains(entry.id) },
                                                      set: { model.setDecoy(entry, $0) }))
            } footer: {
                Text(tr("The decoy vault opens when any other vault name is typed."))
            }
            if entry.createdAt > 0 || (model.usedBefore[entry.id] ?? 0) > 0 {
                Section {
                    Text(Dates.addedAndUsed(entry.createdAt, model.usedBefore[entry.id]))
                        .foregroundStyle(.secondary)
                }
            }
            Section {
                Button(tr("Delete"), role: .destructive) { confirmDelete = true }.vultiDestructive()
            }
        }.listRowBackground(Palette.surfaceContainerHigh) }.vultiList()
        .formStyle(.grouped)
        .navigationTitle(title)
        .toolbar {
            if kind != nil {
                ToolbarItem(placement: .primaryAction) { Button(tr("Edit")) { editing = true }.vultiAction() }
            }
        }
        .sheet(isPresented: $editing) {
            if let kind { ItemForm(model: model, kind: kind, editing: entry).vultiTheme() }
        }
        .sheet(isPresented: $showQR) { WifiQRSheet(item: item).vultiTheme() }
        #if os(iOS)
        .fullScreenCover(item: $gallery) { PhotoGallery(model: model, photos: photos, start: $0.index) }
        #else
        .sheet(item: $gallery) { PhotoGallery(model: model, photos: photos, start: $0.index).vultiTheme() }
        #endif
        .confirmationDialog(tr("Delete {0}?", title), isPresented: $confirmDelete, titleVisibility: .visible) {
            Button(tr("Delete"), role: .destructive) {
                if photos.isEmpty { model.delete(entry) } else { model.deleteItem(entry) }
                if keyHere { model.dropSshDeviceKey(item.fields) }
                if !path.isEmpty { path.removeLast() }
            }
        } message: {
            Text(keyHere ? (model.isMac ? tr("Deletes it from all your devices, and the key from this Mac. Nothing signs with it again.")
                                : tr("Deletes it from all your devices, and the key from this device. Nothing signs with it again."))
                 : photos.isEmpty ? tr("Deletes it from all your devices") : tr("Deletes it and its photos from all your devices"))
        }
    }
}

/// A small picture of a card's or ID's photo: one taken on the form (in
/// memory), or a photo entry, decrypted into memory. Nothing is written.
struct ScanThumbnail: View {
    @ObservedObject var model: AppModel
    var entry: Entry? = nil
    var data: Data? = nil
    @State private var image: CGImage?

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8).fill(Palette.surfaceContainer)
            if let image {
                Image(decorative: image, scale: 1).resizable().scaledToFill()
            } else {
                Image(systemName: "photo").foregroundStyle(.secondary)
            }
        }
        .frame(width: 96, height: 72)
        .clipShape(RoundedRectangle(cornerRadius: 8))
        .task(id: entry?.file?.blob ?? data?.count.description) {
            var bytes = data
            if bytes == nil, let entry { bytes = await model.imageData(entry) }
            guard let bytes else { image = nil; return }
            image = await Task.detached { Self.small(bytes) }.value
        }
    }

    private static func small(_ data: Data) -> CGImage? {
        guard let src = CGImageSourceCreateWithData(data as CFData, nil) else { return nil }
        let opts = [kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                    kCGImageSourceThumbnailMaxPixelSize: 300] as CFDictionary
        return CGImageSourceCreateThumbnailAtIndex(src, 0, opts)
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
            let note = await WifiJoin.join(ssid: item.fields["ssid"] ?? "", password: item.fields["password"] ?? "")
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
                    .buttonStyle(.press)
                    .foregroundStyle(Palette.primary)
                    .accessibilityLabel(reveal ? tr("Hide") : tr("Reveal"))
            }
            Button { Clipboard.copy(value, secret: secret) } label: { Image(systemName: "doc.on.doc") }
                .buttonStyle(.press)
                .foregroundStyle(Palette.primary)
                .accessibilityLabel(tr("Copy {0}", Words.inline(label)))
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
                Text(tr("Scan with the camera to join")).foregroundStyle(.secondary)
            }
            .padding(24)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .navigationTitle(tr("Wi-Fi"))
            #if os(iOS)
            .navigationBarTitleDisplayMode(.inline)
            #endif
            .toolbar {
                ToolbarItem(placement: .confirmationAction) { Button(tr("Done")) { dismiss() }.vultiAction() }
            }
        }
        #if os(macOS)
        .frame(minWidth: 380, minHeight: 460)
        #endif
    }
}
