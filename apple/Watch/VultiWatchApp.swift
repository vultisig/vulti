import SwiftUI
import WatchKit

/// Vulti on the watch: a co-signer for its phone's vault, never a vault of
/// its own (docs/SPEC.md 6.35, docs/APP-UI.md "Co-signers").
@main
struct VultiWatchApp: App {
    @StateObject private var model = WatchModel()
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            WatchHome(model: model)
        }
        .onChange(of: phase, initial: true) { _, p in model.phase(p) }
    }
}
