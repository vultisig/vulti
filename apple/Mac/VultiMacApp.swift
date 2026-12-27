import AppKit
import SwiftUI

@main
struct VultiMacApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var model = AppModel(platform: MacPlatform.info)
    /// Settings, SSH agent: Vulti stays in the menu bar while it is on.
    @AppStorage(SshAgentSetting.key) private var sshAgent = false

    /// One copy of Vulti per account: every copy has the same tailcat
    /// address, so a connection for the copy showing a code could reach
    /// another one, which closes it. A second copy brings the first to the
    /// front and quits, before it makes a model or starts anything. A copy
    /// from before the app's id changed counts too: it uses the same files.
    init() {
        guard let id = Bundle.main.bundleIdentifier else { return }
        let me = ProcessInfo.processInfo.processIdentifier
        let others = Set([id, EarlierMacApp.bundleId])
            .flatMap { NSRunningApplication.runningApplications(withBundleIdentifier: $0) }
            .filter { $0.processIdentifier != me && !$0.isTerminated }
        if let first = others.first {
            first.activate(options: [.activateAllWindows])
            exit(0)
        }
        // The first run under the new id: the settings come along, and with
        // the SSH agent on, Vulti opens at login under this id too.
        if id != EarlierMacApp.bundleId,
           EarlierMacApp.carrySettings(UserDefaults.standard.persistentDomain(forName: EarlierMacApp.bundleId), to: .standard),
           SshAgentSetting.on {
            SshAgentSetting.openAtLogin(true)
        }
    }

    var body: some Scene {
        Window("Vulti", id: "main") {
            RootView(model: model)
                .frame(minWidth: 460, minHeight: 600)
                .onAppear {
                    delegate.attach(model)
                }
                .onReceive(NotificationCenter.default.publisher(for: NSWindow.willCloseNotification)) { n in
                    // Lock when the main window closes (not a sheet or panel).
                    // Not the Vulti Help window.
                    if let w = n.object as? NSWindow, w.sheetParent == nil, !(w is NSPanel),
                       w.styleMask.contains(.titled), w.identifier?.rawValue.hasPrefix("help") != true {
                        model.lock()
                    }
                }
        }
        .windowResizability(.contentMinSize)
        .commands {
            CommandGroup(replacing: .newItem) {}
            // File > Import from iPhone or iPad (Continuity Camera): Take
            // Photo on a nearby iPhone adds it to the unlocked vault.
            ImportFromDevicesCommands()
            // Help > Vulti Help: Docs, in a window of its own.
            CommandGroup(replacing: .help) { HelpMenuItems() }
        }
        Window(tr("Vulti Help"), id: "help") {
            NavigationStack { HelpDocsView().vultiTheme() }
                .frame(minWidth: 480, idealWidth: 640, minHeight: 520, idealHeight: 760)
        }
        .defaultSize(width: 640, height: 760)
        // While the SSH agent is on: Vulti in the menu bar, window open or not.
        MenuBarExtra("Vulti", systemImage: "key.horizontal", isInserted: $sshAgent) { MenuBarItems() }
    }
}

/// The menu-bar item's menu (docs/APP-UI.md "SSH agent").
private struct MenuBarItems: View {
    @Environment(\.openWindow) private var openWindow
    var body: some View {
        Text(tr("SSH agent is on"))
        Button(tr("Open Vulti")) {
            openWindow(id: "main")
            NSApp.activate()
        }
        Divider()
        Button(tr("Quit Vulti")) { NSApp.terminate(nil) }
    }
}

/// Help > Vulti Help: Docs (Privacy and Terms are linked from it and from Settings).
private struct HelpMenuItems: View {
    @Environment(\.openWindow) private var openWindow
    var body: some View {
        Button(tr("Vulti Help")) { openWindow(id: "help") }
            .keyboardShortcut("?", modifiers: .command)
    }
}

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {
    private var activityMonitor: Any?
    private var lockObservers: [(NotificationCenter, NSObjectProtocol)] = []
    private var browser: BrowserService?
    private var agent: AgentService?
    private var ssh: SshAgentService?
    private var sshSetting: NSObjectProtocol?
    private weak var model: AppModel?
    /// An exchange token delivered before the window (and model) appeared.
    private var earlyExchange: UUID?
    /// otpauth:// links delivered before the window (and model) appeared.
    private var earlyLinks: [URL] = []

    /// otpauth:// setup links (Vulti picked under "Set Up Codes In"), and
    /// files opened with Vulti or dropped on its Dock icon.
    func application(_ application: NSApplication, open urls: [URL]) {
        if let model { deliver(urls, to: model) } else { earlyLinks += urls }
    }

    private func deliver(_ urls: [URL], to model: AppModel) {
        let files = urls.filter(\.isFileURL)
        if !files.isEmpty { model.receiveFiles(files) }
        urls.filter { !$0.isFileURL }.forEach(model.receiveOtpauth)
    }

    /// Passwords > Export to app, when AppKit rather than the scene gets it.
    func application(_ application: NSApplication, continue userActivity: NSUserActivity,
                     restorationHandler: @escaping ([any NSUserActivityRestoring]) -> Void) -> Bool {
        guard let token = CredentialExchange.token(userActivity) else { return false }
        if let model { model.receiveExchange(token) } else { earlyExchange = token }
        return true
    }

    /// With the SSH agent on, Vulti keeps running (in the menu bar) after
    /// its window closes; the vault still locks when it does.
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { !SshAgentSetting.on }

    func applicationWillTerminate(_ notification: Notification) {
        browser?.stop()
        agent?.stop()
        ssh?.stop()
        Clipboard.clearSecret()
        // Quit with a file open in Quick Look: nothing has closed the preview.
        AppModel.clearPreviews()
    }

    /// Starts or stops the SSH agent as its setting says.
    private func applySshAgent() {
        guard let ssh else { return }
        if SshAgentSetting.on { ssh.start() } else { ssh.stop() }
    }

    func attach(_ model: AppModel) {
        guard activityMonitor == nil else { return }
        self.model = model
        if let t = earlyExchange { earlyExchange = nil; model.receiveExchange(t) }
        deliver(earlyLinks, to: model)
        earlyLinks = []
        activityMonitor = NSEvent.addLocalMonitorForEvents(
            matching: [.keyDown, .leftMouseDown, .rightMouseDown, .scrollWheel, .mouseMoved]) { [weak model] e in
            model?.activity()
            return e
        }
        let b = BrowserService(model: model)
        b.start()
        browser = b
        let a = AgentService(model: model)
        a.start()
        agent = a
        ssh = SshAgentService(homes: model.homes)
        applySshAgent()
        sshSetting = NotificationCenter.default.addObserver(forName: UserDefaults.didChangeNotification, object: nil,
                                                            queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.applySshAgent() }
        }
        watchForLock(model)
    }

    /// Locks the vault (as the Lock button does) when the screen locks, the
    /// Mac sleeps, or another account is switched to; and looks at the
    /// shared folder again whenever the app comes to the front.
    private func watchForLock(_ model: AppModel) {
        let ws = NSWorkspace.shared.notificationCenter
        let dist = DistributedNotificationCenter.default()
        let lockOn: [(NotificationCenter, Notification.Name)] = [
            (ws, NSWorkspace.willSleepNotification),
            (ws, NSWorkspace.sessionDidResignActiveNotification),
            (dist, Notification.Name("com.apple.screenIsLocked")),
        ]
        for (center, name) in lockOn {
            let o = center.addObserver(forName: name, object: nil, queue: .main) { [weak model] _ in
                MainActor.assumeIsolated {
                    if model?.isUnlocked == true { model?.lock() }
                }
            }
            lockObservers.append((center, o))
        }
        let front = NotificationCenter.default.addObserver(forName: NSApplication.didBecomeActiveNotification,
                                                           object: nil, queue: .main) { [weak model] _ in
            MainActor.assumeIsolated { model?.cameToFront() }
        }
        lockObservers.append((NotificationCenter.default, front))
    }
}

enum MacPlatform {
    /// "dev@mbp": the account and the computer, so copies running in two
    /// macOS accounts on one Mac show up apart on a phone.
    static var macName: String {
        let computer = Host.current().localizedName ?? "Mac"
        let user = NSUserName()
        return user.isEmpty ? computer : "\(user)@\(computer)"
    }

    static var info: PlatformInfo {
        let dir = VaultStore.appSupport()
        let secrets = KeychainStore(service: MacShared.appService)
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
                            deviceName: macName,
                            homes: Homes(dir: dir, secrets: secrets, shared: shared?.dir, quickSecrets: quickSecrets))
    }
}
