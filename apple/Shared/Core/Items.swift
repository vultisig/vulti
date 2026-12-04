// Typed items (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"):
// building new and edited item entries from the core's kinds
// (`itemKinds()`), so every screen and the harness agree on what an item is.
import Foundation

enum Items {
    /// Every kind, in + menu order.
    static let kinds: [ItemKind] = itemKinds()

    static func kind(_ name: String) -> ItemKind? { kinds.first { $0.kind == name } }

    /// What a row and the detail are called.
    static func title(_ item: Item) -> String { itemTitle(item: item) }

    /// A new item entry: no site, username or password, not quick, added now.
    /// `folder` places a note on the Files side ("" for the top).
    static func new(kind: String, title: String, fields: [String: String], notes: String,
                    folder: String = "", now: UInt64 = VaultOps.now()) -> Entry {
        Entry(id: VaultOps.newId(), host: "", username: "", password: "", notes: notes, quick: false,
              createdAt: now, updatedAt: now, deleted: false,
              item: Item(kind: kind, title: title.trimmingCharacters(in: .whitespaces), fields: cleaned(fields),
                         folder: kind == "note" ? folderPath(folder: folder) : ""))
    }

    /// An edit keeps `id`, `createdAt`, the kind and any field this version
    /// does not know; the kind's own fields are replaced by `fields`.
    static func edited(_ e: Entry, title: String, fields: [String: String], notes: String) -> Entry {
        guard let old = e.item else { return e }
        let known = Set(kind(old.kind)?.fields.map(\.key) ?? [])
        var all = old.fields.filter { !known.contains($0.key) }
        for (k, v) in fields { all[k] = v }
        var x = e
        x.item = Item(kind: old.kind, title: title.trimmingCharacters(in: .whitespaces), fields: cleaned(all),
                      folder: old.folder)
        x.notes = notes
        x.host = ""; x.username = ""; x.password = ""; x.quick = false
        return x
    }

    /// Empty fields are left out.
    private static func cleaned(_ fields: [String: String]) -> [String: String] {
        fields.filter { !$0.value.isEmpty }
    }

    /// Save is allowed once the item has a title, a field or (a note) text.
    static func canSave(title: String, fields: [String: String], notes: String) -> Bool {
        !title.trimmingCharacters(in: .whitespaces).isEmpty
            || fields.values.contains { !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
            || !notes.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }
}
