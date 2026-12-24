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
            if model.hasVault { Color.clear.frame(height: 32) }
            label
        }
    }

    @ViewBuilder private var label: some View {
        if model.unsyncedCount == 0, model.hasVault, let at = model.lockedSync {
            // Nothing waiting: the last automatic sync while locked, in the same place.
            Hint(tr("Synced {0}", at.formatted(date: .omitted, time: .shortened)) + (model.lockedSyncRoute.map { " (\(say($0)))" } ?? ""))
                .frame(minHeight: 32)
                .transition(.opacity)
        }
    }
}

/// What the Inbox says under its pending list, one short line each.
enum PendingText {
    /// `own`: something for this device's own vault is listed or counted.
    /// `sharedFrom`: saves for the owner of the shared logins are listed.
    /// `folder`: a Mac account, which hands those over through the Mac itself.
    static func lines(mac: Bool, oneDevice: Bool, own: Bool, sharedFrom: String?, folder: Bool) -> [String] {
        var all: [String] = []
        if own {
            all += [mac ? tr("Not in your vault on this Mac yet.") : tr("Not in your vault on this phone yet."),
                    oneDevice ? tr("Open the vault with your key to save them.")
                              : tr("Unlock with one of your other devices to save them.")]
        }
        if let from = sharedFrom {
            all += [tr("Saved for {0}.", from),
                    folder ? tr("{0} gets them at their next unlock.", from)
                           : tr("Sent when {0}'s device is unlocked nearby, or scan {1}'s share code.", from, from)]
        }
        return all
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
                Text(change.kind == "carried" ? tr("Came {0}", change.at.ago) : change.at.ago)
                    .font(.caption).foregroundStyle(Palette.onSurfaceVariant)
            }
        }
        .padding(.horizontal, 16).padding(.vertical, 12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }
}
