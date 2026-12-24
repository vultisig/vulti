// What a drop or Open With hands the app, as files to keep (docs/APP-UI.md
// "Files from other apps"): files as they are, and a folder as the files in
// it, each with the folder path it sits at under the dropped folder's name.
import Foundation

enum DroppedFiles {
    /// At most this many files from one drop; the rest are left out.
    static let limit = 200

    struct Item: Sendable {
        let url: URL
        /// Where it sat: "" for a file dropped on its own, "Taxes/2025" for a
        /// file in the dropped folder Taxes' subfolder 2025.
        let folder: String
        /// The security-scoped URL the user dropped, to open while it is read.
        let root: URL
    }

    /// The files of `urls`, folders opened (hidden files and the insides of
    /// packages such as .app left out), in name order within each folder.
    /// `skipped`: files past `limit`.
    static func expand(_ urls: [URL], limit: Int = limit) -> (items: [Item], skipped: Int) {
        var items: [Item] = []
        var skipped = 0
        func add(_ item: Item) { if items.count < limit { items.append(item) } else { skipped += 1 } }
        let fm = FileManager.default
        for url in urls where url.isFileURL {
            let scoped = url.startAccessingSecurityScopedResource()
            defer { if scoped { url.stopAccessingSecurityScopedResource() } }
            let values = try? url.resourceValues(forKeys: [.isDirectoryKey, .isPackageKey])
            guard values?.isDirectory == true, values?.isPackage != true else {
                add(Item(url: url, folder: "", root: url)); continue
            }
            let base = url.standardizedFileURL.pathComponents
            let found = (fm.enumerator(at: url, includingPropertiesForKeys: [.isRegularFileKey],
                                       options: [.skipsHiddenFiles, .skipsPackageDescendants])?.allObjects as? [URL]) ?? []
            let files = found.filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true }
                .sorted { $0.path.localizedStandardCompare($1.path) == .orderedAscending }
            for f in files {
                // The dropped folder's name, then the subfolders down to the file.
                let parts = f.standardizedFileURL.deletingLastPathComponent().pathComponents
                let below = parts.count > base.count ? Array(parts[base.count...]) : []
                add(Item(url: f, folder: ([url.lastPathComponent] + below).joined(separator: "/"), root: url))
            }
        }
        return (items, skipped)
    }

    /// `folder` under `parent` ("" for the top).
    static func join(_ parent: String, _ folder: String) -> String {
        [parent, folder].filter { !$0.isEmpty }.joined(separator: "/")
    }
}
