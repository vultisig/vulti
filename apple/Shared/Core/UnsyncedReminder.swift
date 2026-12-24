// The daily reminder (docs/APP-PROTOCOL.md "Daily reminder: saves not
// synced yet"): an owner device (a main vault, no membership) whose inbox
// still holds a save more than 12 hours old says so at 10:00 local time,
// and again each day while it does. The only notification Vulti sends.
//
// The app and the AutoFill extensions both reschedule it whenever the inbox
// changes (they share the container), so a save made only in AutoFill is
// reminded too. Reading the inbox needs no approval: only which items
// there are and when they were written, never what they hold.
import Foundation
import UserNotifications

enum UnsyncedReminder {
    static let idPrefix = "vulti.unsynced."
    /// Requests scheduled ahead, one per day (rescheduled on every change
    /// and whenever the app runs).
    static let days = 14
    static let hour = 10
    static let age: TimeInterval = 12 * 3600

    #if os(macOS)
    static let deviceWord = "Mac"
    #else
    static let deviceWord = "phone"
    #endif

    /// "3 passwords saved on this phone haven't synced yet. ..."
    static func text(_ n: Int, device: String = deviceWord) -> String {
        device == "Mac"
            ? trn(n, "{0} passwords saved on this Mac haven't synced yet. Open Vulti near your other devices to sync them.")
            : trn(n, "{0} passwords saved on this phone haven't synced yet. Open Vulti near your other devices to sync them.")
    }

    // MARK: the setting (on the device, not in the vault)

    private static func offURL(_ main: SharedContainer) -> URL { main.deviceDir.appendingPathComponent("remind-off") }
    private static func askedURL(_ main: SharedContainer) -> URL { main.deviceDir.appendingPathComponent("remind-asked") }

    /// Settings: "Remind me about unsynced passwords", on by default.
    static func isOn(_ main: SharedContainer) -> Bool { !FileManager.default.fileExists(atPath: offURL(main).path) }

    static func setOn(_ on: Bool, main: SharedContainer) {
        if on {
            try? FileManager.default.removeItem(at: offURL(main))
        } else {
            try? FileManager.default.createDirectory(at: main.deviceDir, withIntermediateDirectories: true)
            try? Data().write(to: offURL(main))
        }
        reschedule(main)
    }

    // MARK: when

    /// The saves waiting and when each fires, or nil for no reminder. One
    /// reminder for the device: the saves of every home are counted
    /// together (docs/APP-PROTOCOL.md "Sessions and asks, by vault").
    static func plan(_ main: SharedContainer, now: Date = Date(), calendar: Calendar = .current) -> (count: Int, dates: [Date])? {
        guard isOn(main) else { return nil }
        // This device's own saves: not the copies it carries for another
        // locked device (docs/APP-PROTOCOL.md "Two locked devices").
        let items = main.homes.filter { $0.vault() != nil && $0.member.membership() == nil }.flatMap { $0.ownUnsyncedItems() }
        guard !items.isEmpty else { return nil }
        let oldest = items.compactMap {
            try? $0.resourceValues(forKeys: [.contentModificationDateKey]).contentModificationDate
        }.min() ?? now
        return (items.count, fireDates(oldest: oldest, now: now, calendar: calendar))
    }

    /// The first 10:00 once the oldest save is 12 hours old (and not in
    /// the past), then every day.
    static func fireDates(oldest: Date, now: Date, calendar: Calendar = .current) -> [Date] {
        let due = max(oldest.addingTimeInterval(age), now)
        var first = calendar.date(bySettingHour: hour, minute: 0, second: 0, of: due) ?? due
        if first < due { first = calendar.date(byAdding: .day, value: 1, to: first) ?? first }
        return (0..<days).compactMap { calendar.date(byAdding: .day, value: $0, to: first) }
    }

    // MARK: scheduling

    /// Off in the test harness.
    nonisolated(unsafe) static var enabled = true

    /// After every change to the inbox, and whenever the app runs: the
    /// requests are replaced by what the inbox holds now (none when empty).
    static func reschedule(_ main: SharedContainer) {
        guard enabled else { return }
        let center = UNUserNotificationCenter.current()
        let ids = (0..<days).map { "\(idPrefix)\($0)" }
        center.removePendingNotificationRequests(withIdentifiers: ids)
        guard let p = plan(main) else {
            center.removeDeliveredNotifications(withIdentifiers: ids)
            return
        }
        let body = text(p.count)
        for (i, date) in p.dates.enumerated() {
            let content = UNMutableNotificationContent()
            content.body = body
            let parts = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute], from: date)
            center.add(UNNotificationRequest(identifier: ids[i], content: content,
                                             trigger: UNCalendarNotificationTrigger(dateMatching: parts, repeats: false)))
        }
    }

    /// The first locked save: ask for permission, once. Declining changes
    /// nothing else. An extension that cannot ask leaves it to the app,
    /// which asks the next time it runs with a save waiting.
    static func askOnce(_ main: SharedContainer) {
        guard enabled, isOn(main), !FileManager.default.fileExists(atPath: askedURL(main).path),
              main.homes.contains(where: { $0.vault() != nil && $0.member.membership() == nil && !$0.ownUnsyncedItems().isEmpty }) else { return }
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert]) { _, error in
            if error == nil {
                try? Data().write(to: askedURL(main))
                reschedule(main)
            }
        }
    }

    /// A locked save was just queued (app or extension).
    static func saved(_ main: SharedContainer) {
        askOnce(main)
        reschedule(main)
    }
}
