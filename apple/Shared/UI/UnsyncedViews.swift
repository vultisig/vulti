// The locked home's "unsynced changes" (docs/APP-UI.md "Locked home"): a
// label above the Get field while saves made here have not joined their
// vault, and behind one user check the list of them with how to sync.
import SwiftUI

/// "3 unsynced changes": shown only while there are some. A tap asks for
/// the user check and opens the list.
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
                if model.hasMain, model.newsCount > 0 || model.newsNotes > 0 || model.newsWaiting {
                    Button { model.showNews() } label: {
                        Text(model.newsCount > 0 ? SharedContainer.newsLabel(model.newsCount)
                             : model.newsNotes > 0 ? SharedContainer.usedLabel : SharedContainer.updatesLabel)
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
            Button { model.showUnsynced() } label: {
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
            Hint("Synced \(at.formatted(date: .omitted, time: .shortened))")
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

    /// Saves for the owner of the shared logins. `folder`: a Mac account,
    /// which hands them over through the Mac itself.
    static func shared(from: String, folder: Bool) -> [String] {
        folder ? ["Saved for \(from).", "\(from) gets them at their next unlock."]
               : ["Saved for \(from).",
                  "Sent when \(from)'s device is unlocked nearby, or scan \(from)'s share code."]
    }
}

/// The list: what was saved (never a password), then how it syncs.
struct UnsyncedSheet: View {
    @ObservedObject var model: AppModel
    let list: UnsyncedList
    @Environment(\.dismiss) private var dismiss

    private var own: [UnsyncedChange] { list.changes.filter { !$0.shared } }
    private var shared: [UnsyncedChange] { list.changes.filter(\.shared) }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(spacing: 18) {
                    Text("Unsynced changes")
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(Palette.onSurface)
                        .padding(.top, 8)
                    if !own.isEmpty {
                        group(own, lines: UnsyncedText.own(model.isMac ? "Mac" : "phone",
                                                                   carried: own.filter(\.carried).count, of: own.count))
                        HStack(spacing: 12) {
                            Button("Unlock") { leave { model.askUnlock() } }.buttonStyle(WordStyle())
                            Button { leave { model.scan() } } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                                .buttonStyle(WordStyle())
                        }
                    }
                    if !shared.isEmpty {
                        let from = model.membership?.from ?? "their owner"
                        group(shared, lines: UnsyncedText.shared(from: from, folder: model.isMac))
                        if !model.isMac, own.isEmpty {
                            Button { leave { model.scan() } } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                                .buttonStyle(WordStyle())
                        }
                    }
                    if list.more > 0 { Hint("and \(list.more) more") }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 16)
            }
            Primary("Done") { dismiss() }
                .keyboardShortcut(.defaultAction)
                .padding(.vertical, 16)
        }
        .background(Palette.surface)
        #if os(macOS)
        .frame(width: 400, height: 560)
        #else
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        #endif
    }

    /// Closes the list, then the home screen's own Unlock or Scan.
    private func leave(_ then: @escaping () -> Void) {
        dismiss()
        Task { @MainActor in then() }
    }

    private func group(_ changes: [UnsyncedChange], lines: [String]) -> some View {
        VStack(spacing: 10) {
            VStack(spacing: 0) {
                ForEach(Array(changes.enumerated()), id: \.element.id) { i, c in
                    if i > 0 { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 16) }
                    UnsyncedRow(change: c)
                }
            }
            .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
            VStack(spacing: 2) { ForEach(lines, id: \.self) { Hint($0) } }
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 6)
        }
    }
}

/// The list behind "changes from your other devices": what was added or
/// edited there, then what was used there (never a password), and the
/// unlock that brings it into this device's vault.
struct NewsSheet: View {
    @ObservedObject var model: AppModel
    let list: NewsList
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(spacing: 18) {
                    Text("From your other devices")
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(Palette.onSurface)
                        .padding(.top, 8)
                    if !list.changes.isEmpty {
                        group("Changed", list.changes)
                        if list.more > 0 { Hint("and \(list.more) more") }
                    } else if list.more > 0 {
                        Hint(SharedContainer.newsLabel(list.more))
                    }
                    if !list.used.isEmpty { group("Used", list.used) }
                    VStack(spacing: 2) {
                        Hint("These are in your vault on the other devices.")
                        Hint("Unlock to have them here.")
                    }
                    Button("Unlock") {
                        dismiss()
                        Task { @MainActor in model.askUnlock() }
                    }
                    .buttonStyle(WordStyle())
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 16)
            }
            Primary("Done") { dismiss() }
                .keyboardShortcut(.defaultAction)
                .padding(.vertical, 16)
        }
        .background(Palette.surface)
        #if os(macOS)
        .frame(width: 400, height: 560)
        #else
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        #endif
    }

    private func group(_ title: String, _ rows: [UnsyncedChange]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title).font(.footnote.weight(.semibold)).foregroundStyle(Palette.onSurfaceVariant).padding(.horizontal, 6)
            VStack(spacing: 0) {
                ForEach(Array(rows.enumerated()), id: \.element.id) { i, c in
                    if i > 0 { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 16) }
                    UnsyncedRow(change: c, quiet: true)
                }
            }
            .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
        }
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
