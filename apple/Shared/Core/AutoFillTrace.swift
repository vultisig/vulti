// A few lines on what AutoFill did, kept in the shared group's caches
// (Library/Caches/autofill-events.txt) so they can be read off a phone
// with `devicectl device copy from --domain-type appGroupDataContainer`.
// Never a site, a page or a login: entry points, sizes and counts only.
// iPhone only: the Mac app is not in that group, so opening it there makes
// macOS ask whether Vulti may "access data from other apps".
import Foundation

enum AutoFillTrace {
    static func note(_ s: String) {
        #if os(iOS)
        guard let dir = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: PhoneShared.appGroup)?
            .appendingPathComponent("Library/Caches", isDirectory: true) else { return }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // 26.6 and earlier named the sites here: that file goes.
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("autofill-trace.txt"))
        let url = dir.appendingPathComponent("autofill-events.txt")
        var old = (try? String(contentsOf: url, encoding: .utf8)) ?? ""
        if old.count > 20_000 { old = String(old.suffix(10_000)) }
        let line = "\(ISO8601DateFormatter().string(from: Date())) \(Bundle.main.bundleIdentifier ?? "?") \(s)\n"
        try? (old + line).write(to: url, atomically: true, encoding: .utf8)
        #endif
    }
}
