import AppKit
import SwiftUI

@main
struct VultiMacApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = AppModel(platform: MacPlatform.info)

    var body: some Scene {
        Window("Vulti", id: "main") {
            RootView(model: model)
                .frame(minWidth: 460, minHeight: 600)
                .onAppear {
                    delegate.attach(model)
                }
                .onReceive(NotificationCenter.default.publisher(for: NSWindow.willCloseNotification)) { n in
                    // Lock when the main window closes (not a sheet or panel).
                    if let w = n.object as? NSWindow, w.sheetParent == nil, !(w is NSPanel),
                       w.styleMask.contains(.titled) {
                        model.lock()
                    }
                }
        }
        .windowResizability(.contentMinSize)
        .commands {
            CommandGroup(replacing: .newItem) {}
        }
    }
}

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var activityMonitor: Any?
    private var browser: BrowserService?

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }

    func applicationWillTerminate(_ notification: Notification) {
        browser?.stop()
    }

    func attach(_ model: AppModel) {
        guard activityMonitor == nil else { return }
        activityMonitor = NSEvent.addLocalMonitorForEvents(
            matching: [.keyDown, .leftMouseDown, .rightMouseDown, .scrollWheel, .mouseMoved]) { [weak model] e in
            model?.activity()
            return e
        }
        let b = BrowserService(model: model)
        b.start()
        browser = b
    }
}

enum MacPlatform {
    static var info: PlatformInfo {
        PlatformInfo(isMac: true,
                     deviceName: Host.current().localizedName ?? "Mac",
                     store: VaultStore(dir: VaultStore.appSupport(), secrets: KeychainStore(service: "com.vulti.mac")))
    }
}
