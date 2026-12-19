// The locked home's "unsynced changes" (docs/APP-UI.md "Locked home"): a
// label above the Get field while saves made here have not joined their
// vault. A tap opens the Inbox (InboxViews.swift), which lists them.
import SwiftUI

/// "3 unsynced changes": shown only while there are some. A tap opens the Inbox.
struct UnsyncedLabel: View {
    @ObservedObject var model: AppModel

    var body: some View {
        // Two fixed places (with a vault of its own), so neither line moves when
        // the other comes or goes.
        VStack(spacing: 2) {
            ZStack {
                if model.hasMain { Color.clear.frame(height: 32) }
                label
            }
            ZStack {
                if model.hasMain { Color.clear.frame(height: 32) }
                // What the other devices changed since this one last had the vault, or used (SPEC.md 6.26); a tap lists it.
                if model.hasMain, model.newsCount > 0 || model.newsNotes > 0 {
                    Button { model.showInbox() } label: {
                        Text(model.newsCount > 0 ? SharedContainer.newsLabel(model.newsCount) : SharedContainer.usedLabel)
                            .font(.callout.weight(.medium))
                            .foregroundStyle(Palette.review)
                            .frame(minHeight: 32)
                            .contentShape(Rectangle())
                    }
                    .buttonStyle(.press)
                    .transition(.opacity)
                }
            }
        }
    }

    @ViewBuilder private var label: some View {
        if model.unsyncedCount > 0 {
            Button { model.showInbox() } label: {
                Label(UnsyncedChange.label(model.unsyncedCount), systemImage: "arrow.triangle.2.circlepath")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(Palette.review)
                    .frame(minHeight: 32)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.press)
            .transition(.opacity)
        } else if model.hasMain, let at = model.lockedSync {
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
