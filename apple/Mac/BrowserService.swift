// Open in app (Mac + Chrome, Brave or Firefox): installs the browsers'
// native-messaging manifests for the Vulti extension and serves the bundled
// helper's socket.
import AppKit
import Foundation

@MainActor
final class BrowserService {
    /// Chrome's name for the host (extension/background.js NATIVE_HOST).
    static let hostName = "com.vulti.host"
    /// The extension's id, fixed by the `key` in extension/manifest.json.
    static let extensionId = "cdjidhmjomifpbpcpkfaafcplpjeffge"
    /// The Firefox build's add-on id (scripts/build-extension.sh; the desktop
    /// app's NativeHost.FIREFOX_EXTENSION_ID). Firefox's manifest allows
    /// extension ids (allowed_extensions), not origins.
    static let firefoxExtensionId = "vulti@vulti.app"
    static let helperName = "vulti-native-host"
    static let helperIdentifier = "com.vulti.native-host"

    private let model: AppModel
    private var bridge: BrowserBridge?

    init(model: AppModel) { self.model = model }

    private var helper: URL { Bundle.main.bundleURL.appendingPathComponent("Contents/MacOS/\(Self.helperName)") }

    func start() {
        guard FileManager.default.isExecutableFile(atPath: helper.path) else {
            Log.net("browser: helper missing from the app bundle")
            return
        }
        installManifests()
        let b = BrowserBridge(path: BrowserBridge.defaultPath(),
                              check: .forBundledHelper(helper, identifier: Self.helperIdentifier),
                              actions: ModelActions(model: model))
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
    }

    /// Where each supported browser looks for native-messaging hosts, under
    /// ~/Library/Application Support. Chrome's is always written; another
    /// browser's only when that browser has a profile folder (`profile`) here.
    /// Firefox reads Mozilla/NativeMessagingHosts (MDN Native manifests) and
    /// keeps its profiles in Firefox/.
    private static let browsers: [(profile: String, hosts: String, always: Bool, firefox: Bool)] = [
        ("Google/Chrome", "Google/Chrome/NativeMessagingHosts", true, false),
        ("BraveSoftware/Brave-Browser", "BraveSoftware/Brave-Browser/NativeMessagingHosts", false, false),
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
        let chromium = common.merging(["allowed_origins": ["chrome-extension://\(Self.extensionId)/"]]) { a, _ in a }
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

private struct ModelActions: BrowserActions {
    weak var model: AppModel?

    func query(host: String) async -> Result<[Credential], BrowserFailure> {
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserGet(host)
    }

    func save(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> {
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserSave(host: host, username: username, password: password, url: url)
    }

    func agentFill(host: String) async -> AgentFill? {
        guard let agent = await MainActor.run(body: { model?.agent }) else { return nil }
        return await agent.fill(host: host)
    }

    func agentFilled(rotation: String, report: AgentFillReport) async {
        guard let agent = await MainActor.run(body: { model?.agent }) else { return }
        await agent.filled(rotation, report)
    }
}

extension AppModel {
    /// Fill: the Get flow for the browser's site.
    func browserGet(_ host: String) async -> Result<[Credential], BrowserFailure> {
        guard hasVault else { return .failure(BrowserFailure("No vault")) }
        guard let quick else { return .failure(BrowserFailure("No device key")) }
        do {
            let stale = device?.staleEntries()
            let found = try await quick.get(site: host, rebuildFirst: stale) ?? []
            if stale != nil { device?.markFresh() }
            return .success(found)
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(FailureText.describe(error)))
        }
    }

    /// Save: the Add flow prefilled with the browser's login. The answer
    /// comes when the user saves or closes the form. `url`: the page it was
    /// saved on, shown in the form as the login page when it is one.
    func browserSave(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> {
        guard hasVault else { return .failure(BrowserFailure("No vault")) }
        guard screen == .locked || screen == .unlocked else { return .failure(BrowserFailure("Vulti is busy")) }
        NSApp.activate()
        NSApp.windows.first { $0.styleMask.contains(.titled) && $0.identifier?.rawValue.hasPrefix("help") != true }?.makeKeyAndOrderFront(nil)
        let wasLocked = !isUnlocked
        let saved = await requestAdd(AddDraft(site: host, username: username, password: password,
                                               loginPage: EntryList.loginPage(url, site: host) ?? ""))
        return saved ? .success(wasLocked) : .failure(BrowserFailure("Not saved"))
    }
}
