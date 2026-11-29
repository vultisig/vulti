// Cards, IDs, Wi-Fi networks, secure notes and SSH keys in the unlocked
// vault (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"): the add /
// edit form and the detail, both built from the core's kinds.
import SwiftUI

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
    /// Called with the new entry's id after an add.
    var saved: (String) -> Void = { _ in }
    @Environment(\.dismiss) private var dismiss
    @State private var title = ""
    @State private var values: [String: String] = [:]
    @State private var notes = ""
    @State private var revealed: Set<String> = []
    @State private var saving = false

    private var isNote: Bool { kind.kind == "note" }

    var body: some View {
        NavigationStack {
            Form { Group {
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

struct ItemDetail: View {
    @ObservedObject var model: AppModel
    let entry: Entry
    let item: Item
    @Binding var path: [String]
    @State private var editing = false
    @State private var confirmDelete = false
    @State private var showQR = false

    private var kind: ItemKind? { Items.kind(item.kind) }
    private var title: String { Items.title(item) }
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
                        ItemValueRow(label: f.label, value: item.fields[f.key] ?? "", secret: f.secret, multiline: f.multiline)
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
                    Button { showQR = true } label: { Label("Show QR", systemImage: "qrcode") }.vultiLink()
                } footer: {
                    Text("Another device joins the network by scanning it with its camera.")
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
            if entry.createdAt > 0 {
                Section {
                    Text("Added \(Date(timeIntervalSince1970: TimeInterval(entry.createdAt)).formatted(date: .abbreviated, time: .omitted))")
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
            Text("Deletes it from all three devices")
        }
    }
}

/// One field of an item: masked until revealed when secret, with Copy.
/// A key (several lines) shows in full under its label once revealed.
struct ItemValueRow: View {
    let label: String
    let value: String
    let secret: Bool
    let multiline: Bool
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
                    Text(value)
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
                    Text(secret && !reveal ? String(repeating: "•", count: 10) : value)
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
