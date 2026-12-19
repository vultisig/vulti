// A few lines on what AutoFill did, kept in the shared group's caches
// (Library/Caches/autofill-trace.txt) so they can be read off a phone
// with `devicectl device copy from --domain-type appGroupDataContainer`.
// No site secrets: entry points, sizes and counts only.
import Foundation

enum AutoFillTrace {
    static let group = "group.org.vulti.shared"

    static func note(_ s: String) {
        guard let dir = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group)?
            .appendingPathComponent("Library/Caches", isDirectory: true) else { return }
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let url = dir.appendingPathComponent("autofill-trace.txt")
        var old = (try? String(contentsOf: url, encoding: .utf8)) ?? ""
        if old.count > 20_000 { old = String(old.suffix(10_000)) }
        let line = "\(ISO8601DateFormatter().string(from: Date())) \(Bundle.main.bundleIdentifier ?? "?") \(s)\n"
        try? (old + line).write(to: url, atomically: true, encoding: .utf8)
    }
}
