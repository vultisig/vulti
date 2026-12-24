// Typed items (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"):
// building new and edited item entries from the core's kinds
// (`itemKinds()`), so every screen and the harness agree on what an item is.
import Foundation

enum Items {
    /// Every kind, in + menu order.
    static let kinds: [ItemKind] = itemKinds()

    static func kind(_ name: String) -> ItemKind? { kinds.first { $0.kind == name } }

    /// The last four digits of a card's number, to tell it by; none of a
    /// number under eight digits, where four would be most of it.
    static func lastFour(_ number: String) -> String {
        let d = number.filter(\.isNumber)
        return d.count < 8 ? "" : String(d.suffix(4))
    }

    /// "Card ending 4242", or "Card".
    static func cardLine(_ number: String) -> String {
        let last = lastFour(number)
        return last.isEmpty ? tr("Card") : tr("Card ending {0}", last)
    }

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

/// A date field's value (`ItemField.date`): YYYY-MM-DD as stored, a calendar
/// day for the date picker, and the day as read ("8 Jul 2031").
enum ItemDates {
    /// The day `value` names, at the start of that day in `calendar`; nil
    /// unless it is exactly YYYY-MM-DD and a real day.
    static func date(_ value: String, calendar: Calendar = .gregorianHere) -> Date? {
        let parts = value.split(separator: "-", omittingEmptySubsequences: false)
        guard parts.count == 3, parts[0].count == 4, parts[1].count == 2, parts[2].count == 2,
              parts.allSatisfy({ $0.allSatisfy(\.isASCII) && $0.allSatisfy(\.isNumber) }),
              let y = Int(parts[0]), let m = Int(parts[1]), let d = Int(parts[2]),
              let day = calendar.date(from: DateComponents(year: y, month: m, day: d))
        else { return nil }
        // No 30 February: the day must give back the same text.
        return text(day, calendar: calendar) == value ? day : nil
    }

    /// `date`'s day in `calendar` as YYYY-MM-DD.
    static func text(_ date: Date, calendar: Calendar = .gregorianHere) -> String {
        let c = calendar.dateComponents([.year, .month, .day], from: date)
        return String(format: "%04d-%02d-%02d", c.year ?? 0, c.month ?? 0, c.day ?? 0)
    }

    /// The value as read in `locale` ("8 Jul 2031"); the text as it is when
    /// it is not a date.
    static func readable(_ text: String, locale: Locale = .current, calendar: Calendar = .gregorianHere) -> String {
        guard let day = date(text, calendar: calendar) else { return text }
        let f = DateFormatter()
        f.calendar = calendar
        f.timeZone = calendar.timeZone
        f.locale = locale
        f.setLocalizedDateFormatFromTemplate("dMMMyyyy")
        return f.string(from: day)
    }
}

extension Calendar {
    /// The Gregorian calendar in this device's time zone: stored dates are Gregorian days.
    static var gregorianHere: Calendar {
        var c = Calendar(identifier: .gregorian)
        c.timeZone = .current
        return c
    }
}
