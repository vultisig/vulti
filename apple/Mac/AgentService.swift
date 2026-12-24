// The agents' MCP server (docs/SPEC.md 6.22): serves the bundled vulti-mcp
// helper's socket, answers MCP with AgentMCP, and keeps the rotations
// (AgentRotations) against the unlocked vault. The extension's fills come
// in through BrowserService.
import AppKit
import Foundation

@MainActor
final class AgentService {
    static let helperName = "vulti-mcp"
    static let helperIdentifier = "org.vulti.mcp"

    let rotations: AgentRotations
    private var bridge: BrowserBridge?

    private var helper: URL { Bundle.main.bundleURL.appendingPathComponent("Contents/MacOS/\(Self.helperName)") }

    init(model: AppModel) {
        rotations = AgentRotations(
            session: { [weak model] in await model?.agentSession() },
            approve: { [weak model] ask in
                await MainActor.run {
                    NSApp.activate()
                    NSApp.windows.first { $0.styleMask.contains(.titled) && $0.identifier?.rawValue.hasPrefix("help") != true }?
                        .makeKeyAndOrderFront(nil)
                }
                return await model?.askAgent(ask) ?? nil
            },
            keep: KeychainStore(service: MacShared.appService),
            changed: { [weak model] grant in
                Task { @MainActor in
                    model?.agentGrant = grant.map { AppModel.AgentGrantShown(until: $0.until, count: $0.ids.count) }
                }
            })
        model.agent = rotations
    }

    func start() {
        guard FileManager.default.isExecutableFile(atPath: helper.path) else {
            Log.net("agent: helper missing from the app bundle")
            return
        }
        let rotations = self.rotations
        let b = BrowserBridge(path: VaultStore.appSupport().appendingPathComponent("agent.sock").path,
                              check: .forBundledHelper(helper, identifier: Self.helperIdentifier), frames: {
            await AgentMCP.handleFrame($0, rotations)
        })
        do {
            try b.start()
            bridge = b
        } catch {
            Log.net("agent: \(error.localizedDescription)")
        }
    }

    func stop() {
        bridge?.stop()
        bridge = nil
    }
}
