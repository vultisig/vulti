// Open in app (Mac + Chrome or Brave): installs the browsers' native-messaging
// manifest for the Vulti extension and serves the bundled helper's socket.
import AppKit
import Foundation

@MainActor
final class BrowserService {
    /// Chrome's name for the host (extension/background.js NATIVE_HOST).
    static let hostName = "com.vulti.host"
    /// The extension's id, fixed by the `key` in extension/manifest.json.
    static let extensionId = "cdjidhmjomifpbpcpkfaafcplpjeffge"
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
        installChromeManifest()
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
    /// browser's only when that browser has a profile folder here.
    private static let browsers: [(folder: String, always: Bool)] = [
        ("Google/Chrome", true),
        ("BraveSoftware/Brave-Browser", false),
    ]

    /// <browser>/NativeMessagingHosts/com.vulti.host.json for each browser.
    private func installChromeManifest() {
        let fm = FileManager.default
        let support = fm.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support", isDirectory: true)
        let manifest: [String: Any] = [
            "name": Self.hostName,
            "description": "Vulti",
            "path": helper.path,
            "type": "stdio",
            "allowed_origins": ["chrome-extension://\(Self.extensionId)/"],
        ]
        for browser in Self.browsers {
            let home = support.appendingPathComponent(browser.folder, isDirectory: true)
            guard browser.always || fm.fileExists(atPath: home.path) else { continue }
            let dir = home.appendingPathComponent("NativeMessagingHosts", isDirectory: true)
            do {
                try fm.createDirectory(at: dir, withIntermediateDirectories: true)
                let data = try JSONSerialization.data(withJSONObject: manifest, options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes])
                let url = dir.appendingPathComponent("\(Self.hostName).json")
                if (try? Data(contentsOf: url)) != data { try data.write(to: url, options: .atomic) }
            } catch {
                Log.net("browser: could not install the manifest for \(browser.folder): \(error.localizedDescription)")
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

    func save(host: String, username: String, password: String) async -> Result<Bool, BrowserFailure> {
        guard let model else { return .failure(BrowserFailure("Vulti is closing")) }
        return await model.browserSave(host: host, username: username, password: password)
    }
}

extension AppModel {
    /// Fill: the Get flow for the browser's site.
    func browserGet(_ host: String) async -> Result<[Credential], BrowserFailure> {
        guard hasVault else { return .failure(BrowserFailure("No vault")) }
        guard let quick = quickTier else { return .failure(BrowserFailure("No device key")) }
        do {
            let stale = unlockedDevice?.staleEntries()
            let found = try await quick.get(site: host, rebuildFirst: stale) ?? []
            if stale != nil { unlockedDevice?.markFresh() }
            return .success(found)
        } catch is AuthCancelled {
            return .failure(BrowserFailure("Cancelled"))
        } catch {
            return .failure(BrowserFailure(FailureText.describe(error)))
        }
    }

    /// Save: the Add flow prefilled with the browser's login. The answer
    /// comes when the user saves or closes the form.
    func browserSave(host: String, username: String, password: String) async -> Result<Bool, BrowserFailure> {
        guard hasVault else { return .failure(BrowserFailure("No vault")) }
        guard screen == .locked || screen == .unlocked else { return .failure(BrowserFailure("Vulti is busy")) }
        NSApp.activate()
        NSApp.windows.first { $0.styleMask.contains(.titled) }?.makeKeyAndOrderFront(nil)
        let wasLocked = !isUnlocked
        let saved = await requestAdd(AddDraft(site: host, username: username, password: password, fromBrowser: true))
        return saved ? .success(wasLocked) : .failure(BrowserFailure("Not saved"))
    }
}
