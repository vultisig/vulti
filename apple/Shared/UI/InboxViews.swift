// The Inbox (docs/APP-UI.md "Inbox"): a tray at the top right of the home
// screens, with a count while something waits. Three parts: what arrived
// from the other devices, what waits here to be saved to the vault, and
// which devices are connected right now.
import SwiftUI

/// The tray. A tap opens the Inbox, behind one user check when it has a list to show.
struct InboxButton: View {
    @ObservedObject var model: AppModel

    var body: some View {
        Button { model.showInbox() } label: {
            Image(systemName: model.inboxCount > 0 ? "tray.full" : "tray")
                .font(.system(size: 19, weight: .medium))
                .frame(width: 44, height: 44)
                .contentShape(Rectangle())
                .overlay(alignment: .topTrailing) {
                    if model.inboxCount > 0 {
                        Text(model.inboxCount > 99 ? "99+" : "\(model.inboxCount)")
                            .font(.caption2.weight(.bold))
                            .monospacedDigit()
                            .foregroundStyle(Palette.onPrimary)
                            .padding(.horizontal, 5)
                            .frame(minWidth: 18, minHeight: 18)
                            .background(Palette.primary, in: Capsule())
                            .offset(x: -2, y: 4)
                            .transition(.scale.combined(with: .opacity))
                    }
                }
        }
        .animation(.snappy(duration: 0.2), value: model.inboxCount)
        .accessibilityLabel(model.inboxCount > 0 ? "Inbox, \(model.inboxCount) waiting" : "Inbox")
        .onAppear { model.watchConnections() }
    }
}

struct InboxSheet: View {
    @ObservedObject var model: AppModel
    let list: InboxList
    @Environment(\.dismiss) private var dismiss

    private var own: [UnsyncedChange] { list.waiting.changes.filter { !$0.shared } }
    private var shared: [UnsyncedChange] { list.waiting.changes.filter(\.shared) }
    private var locked: Bool { model.screen == .locked }

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(spacing: 22) {
                    Text("Inbox")
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(Palette.onSurface)
                        .padding(.top, 8)
                    section("Arrived") { arrived }
                    section("Waiting for your vault") { waiting }
                    section("Connection") { connection }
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
        .frame(width: 420, height: 600)
        #else
        .presentationDetents([.large])
        .presentationDragIndicator(.visible)
        #endif
    }

    // MARK: Arrived

    /// What the other devices changed or used since this one last had the vault.
    @ViewBuilder private var arrived: some View {
        let a = list.arrived
        if a.changes.isEmpty && a.used.isEmpty && a.more == 0 {
            note(locked ? "Nothing new from your other devices." : "Everything from your other devices is in your vault.")
        } else {
            if !a.changes.isEmpty { card(a.changes, quiet: true) }
            if a.more > 0 { Hint(a.changes.isEmpty ? SharedContainer.newsLabel(a.more) : "and \(a.more) more") }
            if !a.used.isEmpty {
                Text("Used there").font(.footnote.weight(.semibold)).foregroundStyle(Palette.onSurfaceVariant)
                    .frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 6)
                card(a.used, quiet: true)
            }
            lines(["These are in your vault on the other devices.", "Unlock to have them here."])
        }
    }

    // MARK: Waiting

    /// Saves made while locked, here or carried for another device, not in the vault yet.
    @ViewBuilder private var waiting: some View {
        if own.isEmpty && shared.isEmpty {
            note("Nothing waiting. Saves made while locked wait here until they are in your vault.")
        }
        if !own.isEmpty {
            card(own, quiet: false)
            lines(UnsyncedText.own(model.isMac ? "Mac" : "phone", carried: own.filter(\.carried).count, of: own.count))
        }
        if !shared.isEmpty {
            card(shared, quiet: false)
            lines(UnsyncedText.shared(from: model.membership?.from ?? "their owner", folder: model.isMac))
        }
        if list.waiting.more > 0 { Hint("and \(list.waiting.more) more") }
        if locked, !own.isEmpty || !list.arrived.changes.isEmpty || list.arrived.more > 0 {
            HStack(spacing: 12) {
                Button("Unlock") { leave { model.askUnlock() } }.buttonStyle(WordStyle())
                Button { leave { model.scan() } } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                    .buttonStyle(WordStyle())
            }
        } else if locked, !shared.isEmpty, !model.isMac {
            Button { leave { model.scan() } } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                .buttonStyle(WordStyle())
        }
    }

    // MARK: Connection

    /// Who a session is open with right now, and which way it goes.
    @ViewBuilder private var connection: some View {
        let peers = model.connections
        if peers.isEmpty {
            note("Not connected to another device.")
        } else {
            VStack(spacing: 0) {
                ForEach(Array(peers.enumerated()), id: \.offset) { i, p in
                    if i > 0 { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 16) }
                    HStack(spacing: 12) {
                        Image(systemName: "circle.fill").font(.system(size: 8)).foregroundStyle(Palette.primary)
                        Text(p.name).font(.headline).foregroundStyle(Palette.onSurface).lineLimit(1)
                        Spacer(minLength: 8)
                        Text("Connected by \(p.way)").font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                    }
                    .padding(.horizontal, 16).padding(.vertical, 12)
                    .accessibilityElement(children: .combine)
                }
            }
            .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
        }
        lines([model.lockedSync.map { "Last synced \($0.formatted(date: .omitted, time: .shortened))." },
               peers.isEmpty ? "Devices connect when Vulti is open on both." : nil].compactMap { $0 })
    }

    // MARK: pieces

    private func section<V: View>(_ title: String, @ViewBuilder _ body: () -> V) -> some View {
        VStack(spacing: 10) {
            Text(title).font(.headline).foregroundStyle(Palette.onSurface)
                .frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 6)
            body()
        }
    }

    private func card(_ rows: [UnsyncedChange], quiet: Bool) -> some View {
        VStack(spacing: 0) {
            ForEach(Array(rows.enumerated()), id: \.element.id) { i, c in
                if i > 0 { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 16) }
                UnsyncedRow(change: c, quiet: quiet)
            }
        }
        .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
    }

    private func note(_ text: String) -> some View {
        Text(text).font(.callout).foregroundStyle(Palette.onSurfaceVariant)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 16).padding(.vertical, 14)
            .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
    }

    @ViewBuilder private func lines(_ all: [String]) -> some View {
        if !all.isEmpty {
            VStack(spacing: 2) { ForEach(all, id: \.self) { Hint($0) } }
                .fixedSize(horizontal: false, vertical: true)
                .padding(.horizontal, 6)
        }
    }

    /// Closes the Inbox, then the home screen's own Unlock or Scan.
    private func leave(_ then: @escaping () -> Void) {
        dismiss()
        Task { @MainActor in then() }
    }
}
