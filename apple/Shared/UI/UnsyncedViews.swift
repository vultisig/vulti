// The locked home's line above the Get field (docs/APP-UI.md "Locked home"):
// when the last automatic sync while locked was, with nothing waiting. What
// waits (unsynced changes, changes from the other devices) is the Inbox
// tray's number and its lists (InboxViews.swift), not a line here.
import SwiftUI

/// "Synced 10:24": the last automatic sync while locked, while nothing waits.
struct UnsyncedLabel: View {
    @ObservedObject var model: AppModel

    var body: some View {
        // A fixed place (with a vault of its own), so the field does not move when the line comes or goes.
        ZStack {
            if model.hasMain { Color.clear.frame(height: 32) }
            label
        }
    }

    @ViewBuilder private var label: some View {
        if model.unsyncedCount == 0, model.hasMain, let at = model.lockedSync {
            // Nothing waiting: the last automatic sync while locked, in the same place.
            Hint("Synced \(at.formatted(date: .omitted, time: .shortened))" + (model.lockedSyncRoute.map { " (\($0))" } ?? ""))
                .frame(minHeight: 32)
                .transition(.opacity)
        }
    }
}

/// How unsynced changes sync, one short line each, in the order shown.
enum UnsyncedText {
    /// This device's own vault. `carried`: how many of the rows are copies
    /// it holds for another device or a member, of `count`.
    static func own(_ device: String, carried: Int = 0, of count: Int = 0) -> [String] {
        [carried == 0 ? "Saved on this \(device) while locked."
            : carried == count ? "Saved on other devices while locked. This \(device) holds them for your vault."
            : "Saved while locked, on this \(device) and on other devices.",
         // Automatic sync first: it needs nothing done here.
         "Syncs when one of your other devices is unlocked nearby, or unlock here."]
    }

    /// The Inbox's one line for this device's own vault.
    static func brief(carried: Int, of count: Int) -> String {
        (carried == 0 ? "Saved while locked." : carried == count ? "Saved on other devices." : "Saved while locked, here and elsewhere.")
            + " Syncs when a device is unlocked, here or nearby."
    }

    /// The Inbox's one line for saves that go to the owner of the shared logins.
    static func brief(from: String, folder: Bool) -> String {
        folder ? "For \(from), at their next unlock." : "For \(from), when their device is unlocked nearby."
    }

    /// Saves for the owner of the shared logins. `folder`: a Mac account,
    /// which hands them over through the Mac itself.
    static func shared(from: String, folder: Bool) -> [String] {
        folder ? ["Saved for \(from).", "\(from) gets them at their next unlock."]
               : ["Saved for \(from).",
                  "Sent when \(from)'s device is unlocked nearby, or scan \(from)'s share code."]
    }
}

/// One change: the site and username, what it was, and when.
struct UnsyncedRow: View {
    let change: UnsyncedChange
    /// Already in the vault, on another device: nothing waits, so no amber.
    var quiet = false

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 12) {
            VStack(alignment: .leading, spacing: 2) {
                Text(change.title)
                    .font(.headline)
                    .foregroundStyle(Palette.onSurface)
                    .lineLimit(1)
                if !change.username.isEmpty {
                    Text(change.username).font(.callout).foregroundStyle(Palette.onSurfaceVariant).lineLimit(1)
                }
            }
            Spacer(minLength: 8)
            VStack(alignment: .trailing, spacing: 2) {
                if change.site != nil || change.kind == "carried" {
                    Text(change.what).font(.callout.weight(.medium))
                        .foregroundStyle(quiet ? Palette.onSurfaceVariant : Palette.review)
                }
                // A copy without its note: when it came here, not when it was saved.
                Text(change.kind == "carried" ? "Came \(change.at.ago)" : change.at.ago)
                    .font(.caption).foregroundStyle(Palette.onSurfaceVariant)
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }
}
