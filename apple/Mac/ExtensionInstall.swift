// The Vulti browser extension, shipped inside Vulti.app (Contents/Resources/
// BrowserExtension, copied from extension/ at build time), put where a
// browser can load it with no download (docs/APP-UI.md "Browser extension"):
//
//   ~/Library/Application Support/Vulti/Vulti Extension            Chrome, Edge, Brave, Arc, Vivaldi
//   ~/Library/Application Support/Vulti/Vulti Extension (Firefox)  Firefox (about:debugging)
//
// Chromium loads it with Developer mode, Load unpacked; the manifest's `key`
// keeps the id the native-messaging manifests allow (BrowserService). The
// Firefox copy differs only in its manifest, as scripts/build-extension.sh
// makes it. Each launch copies again when the app's copy changed; a browser
// then needs its reload button (or a restart) to run the new one.
#if os(macOS)
import AppKit
import Foundation

enum ExtensionInstall {
    /// The app's own copy.
    static var bundled: URL? {
        Bundle.main.resourceURL.map { $0.appendingPathComponent("BrowserExtension", isDirectory: true) }
    }

    static var chromiumFolder: URL { VaultStore.appSupport().appendingPathComponent("Vulti Extension", isDirectory: true) }
    static var firefoxFolder: URL { VaultStore.appSupport().appendingPathComponent("Vulti Extension (Firefox)", isDirectory: true) }

    /// Must match scripts/build-extension.sh and BrowserService.firefoxExtensionId.
    static let firefoxId = "vulti@vulti.app"
    static let firefoxMin = "128.0"

    private static let updatedKey = "extensionUpdated"

    /// An installed copy was replaced since the steps were last shown: the
    /// browser runs the old one until its reload button (or a restart).
    static var updated: Bool {
        get { UserDefaults.standard.bool(forKey: updatedKey) }
        set { UserDefaults.standard.set(newValue, forKey: updatedKey) }
    }

    /// Writes both folders when missing or different from the app's copy.
    static func install() {
        guard let src = bundled, FileManager.default.fileExists(atPath: src.appendingPathComponent("manifest.json").path) else {
            Log.net("extension: not in the app bundle")
            return
        }
        do {
            let files = try contents(of: src)
            let replacedC = try write(files, to: chromiumFolder)
            var firefox = files
            if let m = files["manifest.json"] { firefox["manifest.json"] = try firefoxManifest(m) }
            let replacedF = try write(firefox, to: firefoxFolder)
            if replacedC || replacedF { updated = true }
        } catch {
            Log.net("extension: \(error.localizedDescription)")
        }
    }

    /// Relative path to bytes, every regular file under `dir`.
    static func contents(of dir: URL) throws -> [String: Data] {
        var out: [String: Data] = [:]
        let base = dir.resolvingSymlinksInPath().standardizedFileURL.path
        guard let e = FileManager.default.enumerator(at: dir, includingPropertiesForKeys: [.isRegularFileKey]) else { return out }
        for case let url as URL in e {
            guard (try? url.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true,
                  url.lastPathComponent != ".DS_Store" else { continue }
            let full = url.resolvingSymlinksInPath().standardizedFileURL.path
            guard full.hasPrefix(base + "/") else { continue }
            out[String(full.dropFirst(base.count + 1))] = try Data(contentsOf: url)
        }
        return out
    }

    /// Replaces `dir` with exactly `files` unless it already holds them.
    /// True when an existing, different copy was replaced.
    @discardableResult
    static func write(_ files: [String: Data], to dir: URL) throws -> Bool {
        let fm = FileManager.default
        let existed = fm.fileExists(atPath: dir.path)
        if existed, (try? contents(of: dir)) == files { return false }
        let tmp = dir.deletingLastPathComponent().appendingPathComponent(".\(dir.lastPathComponent).new", isDirectory: true)
        try? fm.removeItem(at: tmp)
        for (path, data) in files {
            let to = tmp.appendingPathComponent(path)
            try fm.createDirectory(at: to.deletingLastPathComponent(), withIntermediateDirectories: true)
            try data.write(to: to)
        }
        if existed {
            _ = try fm.replaceItemAt(dir, withItemAt: tmp)
        } else {
            try fm.createDirectory(at: dir.deletingLastPathComponent(), withIntermediateDirectories: true)
            try fm.moveItem(at: tmp, to: dir)
        }
        return existed
    }

    /// The Firefox manifest: no `key`, background scripts (no service
    /// workers in Firefox MV3), and the gecko id the host manifest allows.
    static func firefoxManifest(_ chromium: Data) throws -> Data {
        guard var m = try JSONSerialization.jsonObject(with: chromium) as? [String: Any] else {
            throw CocoaError(.fileReadCorruptFile)
        }
        m.removeValue(forKey: "key")
        m["background"] = ["scripts": ["background.js"]]
        m["browser_specific_settings"] = ["gecko": [
            "id": firefoxId,
            "strict_min_version": firefoxMin,
            "data_collection_permissions": ["required": ["none"]],
        ]]
        return try JSONSerialization.data(withJSONObject: m, options: [.prettyPrinted, .sortedKeys])
    }

    /// Shows the folder for `browser` selected in Finder, to drag onto the
    /// browser's extensions page (or pick in Load unpacked).
    static func reveal(firefox: Bool) {
        install()
        let folder = firefox ? firefoxFolder : chromiumFolder
        NSWorkspace.shared.activateFileViewerSelecting([firefox ? folder.appendingPathComponent("manifest.json") : folder])
    }
}
#endif
