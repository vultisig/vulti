// Open in app (Mac + Chrome, Brave, Edge, Chromium, Vivaldi, Arc, Firefox or
// Safari): puts the bundled extension where the browsers load it
// (ExtensionInstall), installs the browsers' native-messaging manifests for
// it, and serves two sockets: the bundled helper's (Chrome and the others)
// and the Safari extension's, in the App Group container where its sandbox
// reaches.
import AppKit
import Foundation

@MainActor
final class BrowserService {
    /// Chrome's name for the host (extension/background.js NATIVE_HOST).
    static let hostName = "com.vulti.host"
    /// The extension's id, in the Chrome Web Store and unpacked: fixed by the
    /// `key` in extension/manifest.json, which is the store item's public key.
    static let extensionId = "lpoabbcehnneneflmhfkmfahdhieedgm"
    /// The id before the store's (until 2026-12-22): a browser runs a copy
    /// loaded then until its reload button, so it may still connect.
    static let earlierExtensionId = "cdjidhmjomifpbpcpkfaafcplpjeffge"
    /// The Firefox build's add-on id (scripts/build-extension.sh; the desktop
    /// app's NativeHost.FIREFOX_EXTENSION_ID). Firefox's manifest allows
    /// extension ids (allowed_extensions), not origins.
    static let firefoxExtensionId = "vulti@vulti.app"
    static let helperName = "vulti-native-host"
    static let helperIdentifier = "org.vulti.native-host"
    /// The Safari web extension (VultiSafari.appex in PlugIns).
    static let safariIdentifier = "org.vulti.app.safari"

    private let model: AppModel
    private var bridge: BrowserBridge?
    private var safariBridge: BrowserBridge?

    /// <App Group container>/safari.sock; the extension's handler computes the same.
    static func safariSocketPath() -> String? {
        guard let id = MacShared.appGroup,
              let dir = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: id) else { return nil }
        return dir.appendingPathComponent("safari.sock").path
    }

    private var safariExtension: URL? {
        Bundle.main.builtInPlugInsURL?.appendingPathComponent("VultiSafari.appex/Contents/MacOS/VultiSafari")
    }

    init(model: AppModel) { self.model = model }

    private var helper: URL { Bundle.main.bundleURL.appendingPathComponent("Contents/MacOS/\(Self.helperName)") }

    func start() {
        ExtensionInstall.install()
        startSafari()
        guard FileManager.default.isExecutableFile(atPath: helper.path) else {
            Log.net("browser: helper missing from the app bundle")
            return
        }
        installManifests()
        let b = BrowserBridge(path: BrowserBridge.defaultPath(),
                              check: .forBundledHelper(helper, identifier: Self.helperIdentifier),
                              actions: BrowserModelActions(model: model))
        do {
            try b.start()
            bridge = b
        } catch {
            Log.net("browser: \(error.localizedDescription)")
        }
    }

    func stop() {
        bridge?.stop()
        bridge = nil
        safariBridge?.stop()
        safariBridge = nil
    }

    /// The Safari extension's socket: only that extension, by its signature.
    /// It is never "started by a browser" (its parent is launchd), so an
    /// agent's fill is not answered there.
    private func startSafari() {
        guard let exe = safariExtension, FileManager.default.isExecutableFile(atPath: exe.path),
              let path = Self.safariSocketPath() else { return }
        let b = BrowserBridge(path: path, check: .forBundledHelper(exe, identifier: Self.safariIdentifier),
                              actions: BrowserModelActions(model: model))
        do {
            try b.start()
            safariBridge = b
        } catch {
            Log.net("browser: safari: \(error.localizedDescription)")
        }
    }

    /// Where each supported browser looks for native-messaging hosts, under
    /// ~/Library/Application Support. Chrome's is always written; another
    /// browser's only when that browser has a profile folder (`profile`) here.
    /// Firefox reads Mozilla/NativeMessagingHosts (MDN Native manifests) and
    /// keeps its profiles in Firefox/. Edge, Chromium, Vivaldi and Arc take
    /// the Chrome Web Store extension, so its id, and read NativeMessagingHosts
    /// in their own user data folder (Arc's is Arc/User Data).
    private static let browsers: [(profile: String, hosts: String, always: Bool, firefox: Bool)] = [
        ("Google/Chrome", "Google/Chrome/NativeMessagingHosts", true, false),
        ("BraveSoftware/Brave-Browser", "BraveSoftware/Brave-Browser/NativeMessagingHosts", false, false),
        ("Microsoft Edge", "Microsoft Edge/NativeMessagingHosts", false, false),
        ("Chromium", "Chromium/NativeMessagingHosts", false, false),
        ("Vivaldi", "Vivaldi/NativeMessagingHosts", false, false),
        ("Arc/User Data", "Arc/User Data/NativeMessagingHosts", false, false),
        ("Firefox", "Mozilla/NativeMessagingHosts", false, true),
    ]

    /// <hosts folder>/com.vulti.host.json for each browser.
    private func installManifests() {
        let fm = FileManager.default
        let support = fm.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support", isDirectory: true)
        let common: [String: Any] = [
            "name": Self.hostName,
            "description": "Vulti",
            "path": helper.path,
            "type": "stdio",
        ]
        let chromium = common.merging(["allowed_origins": [Self.extensionId, Self.earlierExtensionId].map { "chrome-extension://\($0)/" }]) { a, _ in a }
        let firefox = common.merging(["allowed_extensions": [Self.firefoxExtensionId]]) { a, _ in a }
        for browser in Self.browsers {
            let home = support.appendingPathComponent(browser.profile, isDirectory: true)
            guard browser.always || fm.fileExists(atPath: home.path) else { continue }
            let dir = support.appendingPathComponent(browser.hosts, isDirectory: true)
            let manifest = browser.firefox ? firefox : chromium
            do {
                try fm.createDirectory(at: dir, withIntermediateDirectories: true)
                let data = try JSONSerialization.data(withJSONObject: manifest, options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes])
                let url = dir.appendingPathComponent("\(Self.hostName).json")
                if (try? Data(contentsOf: url)) != data { try data.write(to: url, options: .atomic) }
            } catch {
                Log.net("browser: could not install the manifest for \(browser.profile): \(error.localizedDescription)")
            }
        }
    }
}

extension AppModel: BrowserModel {
    var browserAuth: any Authenticator { auth }
    var vaultOpen: Bool { device != nil }
    var browserEntries: [Entry] { contents.entries }
    var browserIdle: Bool { screen == .locked || screen == .unlocked }
    var browserAgent: AgentRotations? { agent }

    func browserAdd(site: String, username: String, password: String, loginPage: String) async -> Bool {
        await add(site: site, username: username, password: password, loginPage: loginPage)
    }

    func browserSaved() {
        refreshUnsynced()
        refreshOtherInbox()
    }

    func browserShow(entry id: String) {
        NSApp.activate()
        NSApp.windows.first { $0.styleMask.contains(.titled) && $0.identifier?.rawValue.hasPrefix("help") != true }?.makeKeyAndOrderFront(nil)
        openEntry = id
    }
}
