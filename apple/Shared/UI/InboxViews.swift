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

    /// The rows still waiting: one whose save has reached the vault since the list was opened goes.
    private var stillWaiting: [UnsyncedChange] {
        guard let refs = model.inboxRefs else { return list.waiting.changes }
        return list.waiting.changes.filter { $0.ref.isEmpty || refs.contains($0.ref) }
    }
    /// Waiting saves with no row: past what one look opens, or saved since.
    private var moreWaiting: Int {
        guard let refs = model.inboxRefs else { return list.waiting.more }
        return refs.subtracting(list.waiting.changes.map(\.ref)).count
    }
    /// Notes from the other devices with no row: past what one look opens, or come since.
    private var moreArrived: Int { list.arrived.more + max(0, model.newsNotes - model.inboxNewsAtOpen) }
    private var own: [UnsyncedChange] { stillWaiting.filter { !$0.shared } }
    private var shared: [UnsyncedChange] { stillWaiting.filter(\.shared) }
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
        if a.changes.isEmpty && a.used.isEmpty && moreArrived == 0 {
            note("Nothing new.")
        } else {
            if !a.changes.isEmpty { card(a.changes, quiet: true) }
            if moreArrived > 0 { Hint(a.changes.isEmpty ? SharedContainer.newsLabel(moreArrived) : "and \(moreArrived) more") }
            if !a.used.isEmpty {
                Text("Used there").font(.footnote.weight(.semibold)).foregroundStyle(Palette.onSurfaceVariant)
                    .frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 6)
                card(a.used, quiet: true)
            }
            lines(["Already in your vault. Unlock to have them here."])
        }
    }

    // MARK: Waiting

    /// Saves made while locked, here or carried for another device, not in the vault yet.
    @ViewBuilder private var waiting: some View {
        if own.isEmpty && shared.isEmpty && moreWaiting == 0 {
            note("Nothing waiting.")
        }
        if !own.isEmpty {
            card(own, quiet: false)
            lines([UnsyncedText.brief(carried: own.filter(\.carried).count, of: own.count)])
        }
        if !shared.isEmpty {
            card(shared, quiet: false)
            lines([UnsyncedText.brief(from: model.membership?.from ?? "their owner", folder: model.isMac)])
        }
        if moreWaiting > 0 { Hint(own.isEmpty && shared.isEmpty ? UnsyncedChange.label(moreWaiting) : "and \(moreWaiting) more") }
        if locked, !own.isEmpty || !list.arrived.changes.isEmpty || moreArrived > 0 {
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

    /// Who a session is open with right now and which way it goes; then the
    /// devices this one keeps trying, and what became of the last try.
    @ViewBuilder private var connection: some View {
        let peers = model.connections
        let waiting = model.connectionsWaiting
        let rows: [(name: String, on: Bool, text: String)] =
            peers.map { ($0.name, true, "Connected (\($0.way))") }
            + waiting.map { (model.deviceName($0), false, Self.said($0)) }
        if rows.isEmpty {
            note("Not connected.")
        } else {
            VStack(spacing: 0) {
                ForEach(Array(rows.enumerated()), id: \.offset) { i, r in
                    if i > 0 { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 16) }
                    HStack(spacing: 12) {
                        Image(systemName: "circle.fill").font(.system(size: 8))
                            .foregroundStyle(r.on ? Palette.primary : Palette.outlineVariant)
                        Text(r.name).font(.headline).foregroundStyle(Palette.onSurface).lineLimit(1)
                        Spacer(minLength: 8)
                        Text(r.text).font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                    }
                    .padding(.horizontal, 16).padding(.vertical, 12)
                    .accessibilityElement(children: .combine)
                }
            }
            .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
        }
        lines([model.lockedSync.map { "Last synced \($0.formatted(date: .omitted, time: .shortened))." },
               Self.hint(waiting, connected: !peers.isEmpty)].compactMap { $0 })
    }

    /// What became of the last try to reach a device, with when.
    static func said(_ w: Connections.Waiting) -> String {
        let at = w.at.formatted(date: .omitted, time: .shortened)
        switch w.attempt {
        case .trying: return "Connecting…"
        case .noAnswer: return "No answer, \(at)"
        case .refused: return "Refused, \(at)"
        case .failed: return "Failed, \(at)"
        case .ended: return "Disconnected, \(at)"
        case .noAddress: return "No address yet"
        }
    }

    /// One line on what to do about the rows that are not connected: the likeliest cause first.
    static func hint(_ waiting: [Connections.Waiting], connected: Bool) -> String? {
        if waiting.contains(where: { $0.attempt == .noAnswer || $0.attempt == .ended }) { return "Open Vulti on the other device." }
        if waiting.contains(where: { $0.attempt == .noAddress }) { return "Unlock with it once, on the same Wi-Fi." }
        if waiting.contains(where: { $0.attempt == .refused || $0.attempt == .failed }) { return "Tries again every minute." }
        return waiting.isEmpty && !connected ? "Open Vulti on both devices." : nil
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
