// The Inbox (docs/APP-UI.md "Inbox"): a tray at the top left of the locked
// home and the top right of the list, with a count while something waits. Three parts: the logins
// used on the other devices and by which, what is pending (not in this
// device's vault yet, whether saved here while locked or changed on
// another device), and which devices are connected right now.
import SwiftUI

/// The tray. A tap opens the Inbox, while locked behind one user check when it has a list to show.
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
        .accessibilityLabel(model.inboxCount > 0 ? tr("Inbox, {0} pending", model.inboxCount) : tr("Inbox"))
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
    private var moreArrived: Int { max(list.arrived.more, 0) + max(0, model.newsNotes - model.inboxNewsAtOpen) }
    /// Everything not in this device's vault yet, newest first: saves made
    /// while locked (here, or held for another device) and what the other
    /// devices changed.
    private var pending: [UnsyncedChange] { (stillWaiting + list.arrived.changes).sorted { $0.at > $1.at } }
    private var more: Int { moreWaiting + moreArrived }
    private var locked: Bool { model.screen == .locked }
    /// Recent Activity shows this many until it is expanded.
    private static let activityShown = 5
    @State private var allActivity = false

    var body: some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(spacing: 22) {
                    Text(tr("Inbox"))
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(Palette.onSurface)
                        .padding(.top, 8)
                    section(tr("Recent Activity")) { activity }
                    section(tr("Pending Items")) { pendingPart }
                    section(tr("Connection")) { connection }
                }
                .padding(.horizontal, 20)
                .padding(.vertical, 16)
            }
            Primary(tr("Done")) { dismiss() }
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

    // MARK: Recent Activity

    /// The logins used on the other devices, newest first, each with the device: five, then the rest on a tap.
    @ViewBuilder private var activity: some View {
        let rows = list.arrived.used
        if rows.isEmpty {
            note(tr("No recent activity on your other devices."))
        } else {
            card(allActivity ? rows : Array(rows.prefix(Self.activityShown)), quiet: true)
            if !allActivity, rows.count > Self.activityShown {
                Button(tr("Show {0} more", rows.count - Self.activityShown)) { withAnimation(.snappy(duration: 0.2)) { allActivity = true } }
                    .buttonStyle(WordStyle())
            }
        }
    }

    // MARK: Pending

    /// One list, because one thing saves all of it: an unlock with another device.
    @ViewBuilder private var pendingPart: some View {
        let rows = pending
        // Something for this device's own vault, not only saves for the owner of shared logins.
        let own = more > 0 || rows.contains { !$0.shared }
        if rows.isEmpty && more == 0 {
            note(locked ? tr("Nothing pending.") : tr("Nothing pending. Everything is in your vault."))
        } else {
            if !rows.isEmpty { card(rows, quiet: false) }
            if more > 0 { Hint(rows.isEmpty ? tr("{0} pending", more) : tr("and {0} more", more)) }
            lines(PendingText.lines(mac: model.isMac, oneDevice: model.mainOneDevice, own: own,
                                    sharedFrom: rows.contains(where: \.shared) ? model.membership?.from ?? tr("their owner") : nil,
                                    folder: model.isMac))
            if locked, own {
                HStack(spacing: 12) {
                    Button(tr("Unlock")) { leave { model.askUnlock() } }.buttonStyle(WordStyle())
                    Button { leave { model.scan() } } label: { Label(tr("Scan"), systemImage: "qrcode.viewfinder") }
                        .buttonStyle(WordStyle())
                }
            } else if locked, !model.isMac {
                Button { leave { model.scan() } } label: { Label(tr("Scan"), systemImage: "qrcode.viewfinder") }
                    .buttonStyle(WordStyle())
            }
        }
    }

    // MARK: Connection

    /// Who a session is open with right now and which way it goes; then the
    /// devices this one keeps trying, and what became of the last try.
    @ViewBuilder private var connection: some View {
        let peers = model.connections
        let waiting = model.connectionsWaiting
        let rows: [(name: String, on: Bool, text: String)] =
            peers.map { ($0.name, true, tr("Connected ({0})", say($0.way))) }
            + waiting.map { (model.deviceName($0), false, Self.said($0)) }
        if rows.isEmpty {
            note(tr("Not connected."))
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
        lines([model.lockedSync.map { tr("Last synced {0}.", $0.formatted(date: .omitted, time: .shortened)) },
               Self.hint(waiting, connected: !peers.isEmpty)].compactMap { $0 })
    }

    /// What became of the last try to reach a device, with when.
    static func said(_ w: Connections.Waiting) -> String {
        let at = w.at.formatted(date: .omitted, time: .shortened)
        switch w.attempt {
        case .trying: return tr("Connecting…")
        case .noAnswer: return tr("No answer, {0}", at)
        case .refused: return tr("Refused, {0}", at)
        case .failed: return tr("Failed, {0}", at)
        case .ended: return tr("Disconnected, {0}", at)
        case .noAddress: return tr("No address yet")
        }
    }

    /// One line on what to do about the rows that are not connected: the likeliest cause first.
    static func hint(_ waiting: [Connections.Waiting], connected: Bool) -> String? {
        if waiting.contains(where: { $0.attempt == .noAnswer || $0.attempt == .ended }) { return tr("Open Vulti on the other device.") }
        if waiting.contains(where: { $0.attempt == .noAddress }) { return tr("Unlock with it once, on the same Wi-Fi.") }
        if waiting.contains(where: { $0.attempt == .refused || $0.attempt == .failed }) { return tr("Tries again every minute.") }
        return waiting.isEmpty && !connected ? tr("Open Vulti on both devices.") : nil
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
