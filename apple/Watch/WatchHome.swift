// The watch's one screen, and the question over it (docs/APP-UI.md
// "Co-signers"): one sign and one line, in the middle of every size.
// Nothing scrolls, so nothing is ever half off the screen.
import SwiftUI

private let gold = Color(red: 0xE9 / 255, green: 0xC0 / 255, blue: 0x88 / 255)

struct WatchHome: View {
    @ObservedObject var model: WatchModel
    @State private var stopping = false

    var body: some View {
        switch model.joining {
        case .ask(let phone):
            Question(line: tr("Help {0} unlock?", phone), yes: tr("Be a co-signer"), sign: "checkmark", color: gold,
                     no: { model.answer(nil) }, act: { model.answer(WatchModel.ownName) })
        case .adding:
            Middle { ProgressView().tint(gold).fixedSize() }
        case .done:
            Middle { Sign("checkmark.circle.fill", gold); Line(tr("Added")) }
        case .failed(let why):
            Middle { Sign("xmark.circle.fill", .red); Line(why) }
                .contentShape(Rectangle())
                .onTapGesture { model.joining = nil }
        case nil:
            if stopping, !model.helps.isEmpty {
                Question(line: tr("Stop helping {0}?", model.phone), yes: tr("Stop"), sign: "stop.fill", color: .red,
                         no: { stopping = false }, act: { stopping = false; model.helps.forEach(model.stop) })
            } else {
                home
            }
        }
    }

    private var home: some View {
        Middle(more: model.helps.isEmpty ? nil : { stopping = true }) {
            if model.helps.isEmpty {
                Sign("key.fill", gold)
            } else {
                Sign(model.ready ? "checkmark.shield.fill" : "shield", model.ready ? gold : .secondary)
            }
            Line(model.status)
            Text(Self.version).font(.system(size: 10)).foregroundStyle(.secondary)
                .accessibilityLabel(tr("Version {0}", Self.version))
        }
    }

    /// The version and build, as on the other apps' home screens.
    private static let version: String = {
        let i = Bundle.main.infoDictionary
        return "\(i?["CFBundleShortVersionString"] as? String ?? "?") (\(i?["CFBundleVersion"] as? String ?? "?"))"
    }()
}

/// The middle of the whole screen, not of what the clock leaves: clear of the clock and the round corners.
private struct Middle<Content: View>: View {
    /// The ⋯ at the bottom edge, if the page has one.
    var more: (() -> Void)?
    @ViewBuilder let content: Content
    var body: some View {
        VStack(spacing: 8) { content }
            .padding(.horizontal, 12)
            .padding(.vertical, 34)
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .overlay(alignment: .bottom) {
                if let more {
                    Button(action: more) {
                        Image(systemName: "ellipsis").font(.body.weight(.semibold)).foregroundStyle(.secondary)
                            .frame(width: 60, height: 36).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(tr("Stop being a co-signer"))
                }
            }
            .ignoresSafeArea()
    }
}

private struct Sign: View {
    let name: String
    let color: Color
    init(_ name: String, _ color: Color) { self.name = name; self.color = color }
    var body: some View { Image(systemName: name).font(.system(size: 44)).foregroundStyle(color).accessibilityHidden(true) }
}

/// The page's words. A long phone name gets smaller before it is cut.
private struct Line: View {
    let text: String
    init(_ text: String) { self.text = text }
    var body: some View {
        Text(text).font(.headline).multilineTextAlignment(.center).lineLimit(3).minimumScaleFactor(0.6)
    }
}

private struct Question: View {
    let line: String, yes: String, sign: String
    let color: Color
    let no: () -> Void, act: () -> Void
    var body: some View {
        Middle {
            Line(line).padding(.bottom, 8)
            HStack(spacing: 20) {
                Round("xmark", tr("Cancel"), Color(white: 0.2), front: .white, act: no)
                Round(sign, yes, color, act: act)
            }
        }
    }
}

private struct Round: View {
    let sign: String, label: String
    let back: Color, front: Color
    let act: () -> Void
    init(_ sign: String, _ label: String, _ back: Color, front: Color = .black, act: @escaping () -> Void) {
        self.sign = sign; self.label = label; self.back = back; self.front = front; self.act = act
    }
    var body: some View {
        Button(action: act) {
            Image(systemName: sign).font(.title3.weight(.bold)).foregroundStyle(front)
                .frame(width: 56, height: 56).background(back, in: Circle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(label)
    }
}
