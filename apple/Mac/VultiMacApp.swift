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
    private weak var model: AppModel?
    /// An exchange token delivered before the window (and model) appeared.
    private var earlyExchange: UUID?
    /// otpauth:// links delivered before the window (and model) appeared.
    private var earlyLinks: [URL] = []

    /// otpauth:// setup links (Vulti picked under "Set Up Codes In").
    func application(_ application: NSApplication, open urls: [URL]) {
        if let model { urls.forEach(model.receiveOtpauth) } else { earlyLinks += urls }
    }

    /// Passwords > Export to app, when AppKit rather than the scene gets it.
    func application(_ application: NSApplication, continue userActivity: NSUserActivity,
                     restorationHandler: @escaping ([any NSUserActivityRestoring]) -> Void) -> Bool {
        guard let token = CredentialExchange.token(userActivity) else { return false }
        if let model { model.receiveExchange(token) } else { earlyExchange = token }
        return true
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }

    func applicationWillTerminate(_ notification: Notification) {
        browser?.stop()
    }

    func attach(_ model: AppModel) {
        guard activityMonitor == nil else { return }
        self.model = model
        if let t = earlyExchange { earlyExchange = nil; model.receiveExchange(t) }
        earlyLinks.forEach(model.receiveOtpauth)
        earlyLinks = []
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
        let dir = VaultStore.appSupport()
        let secrets = KeychainStore(service: "com.vulti.mac")
        // As on the iPhone, the main vault's files and the quick key go
        // where the AutoFill extension can read them (MacShared.swift).
        var shared: SharedContainer?
        var quickSecrets: SecretStore = secrets
        if let container = MacShared.container(), let groupSecrets = MacShared.quickSecrets() {
            shared = container
            if MacShared.migrate(appDir: dir, to: container, oldSecrets: secrets, newSecrets: groupSecrets) {
                quickSecrets = groupSecrets
            }
        }
        return PlatformInfo(isMac: true,
                            deviceName: Host.current().localizedName ?? "Mac",
                            store: VaultStore(dir: dir, secrets: secrets, shared: shared, quickSecrets: quickSecrets))
    }
}
