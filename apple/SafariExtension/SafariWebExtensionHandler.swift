// The Vulti Safari web extension's native side (extension/, wrapped for
// Safari). Safari hands each `runtime.sendNativeMessage` to this handler;
// it holds no keys and makes no decisions: it relays the message to the
// running Vulti app over the socket in the shared App Group container
// (BrowserService's Safari bridge, which checks this extension's code
// signature) and returns the reply, launching the app first if needed,
// like vulti-native-host does for Chrome.
import AppKit
import Darwin
import Foundation
import SafariServices

final class SafariWebExtensionHandler: NSObject, NSExtensionRequestHandling {
    func beginRequest(with context: NSExtensionContext) {
        let item = context.inputItems.first as? NSExtensionItem
        let message = item?.userInfo?[SFExtensionMessageKey]
        DispatchQueue.global(qos: .userInitiated).async {
            let reply = Relay.send(message)
            let out = NSExtensionItem()
            out.userInfo = [SFExtensionMessageKey: reply]
            context.completeRequest(returningItems: [out], completionHandler: nil)
        }
    }
}

enum Relay {
    static let maxFrame = 1 << 20

    static func failure(_ s: String) -> [String: Any] { ["ok": false, "error": s] }

    static func send(_ message: Any?) -> [String: Any] {
        guard let message, JSONSerialization.isValidJSONObject(message),
              let body = try? JSONSerialization.data(withJSONObject: message) else { return failure("unrecognised request") }
        guard let path = socketPath() else { return failure("Vulti app not found (no shared container)") }
        let fd = connectSocket(path) ?? (startsApp(message) ? launchAndConnect(path) : nil)
        guard let fd else { return failure("Vulti app did not start (\(lastError.isEmpty ? "no socket" : lastError))") }
        defer { close(fd) }
        // The app closes at once on a helper it does not know as its own.
        guard writeFrame(fd, body), let reply = readFrame(fd) else { return failure("Vulti app closed the connection") }
        return (try? JSONSerialization.jsonObject(with: reply)) as? [String: Any] ?? failure("Vulti app closed")
    }

    /// <App Group container>/safari.sock (BrowserService.safariSocketPath).
    static func socketPath() -> String? {
        guard let group = Bundle.main.object(forInfoDictionaryKey: "VultiAppGroup") as? String,
              let dir = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) else { return nil }
        return dir.appendingPathComponent("safari.sock").path
    }

    /// An agent's fill check and a member's code-ask poll run on every page:
    /// never a reason to start the app (as vulti-native-host).
    static func startsApp(_ message: Any) -> Bool {
        guard let type = (message as? [String: Any])?["type"] as? String else { return true }
        return !type.hasPrefix("agent-") && type != "code-ask-status"
    }

    /// Vulti.app, the app this extension is inside.
    static var app: URL? {
        let u = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        return u.pathExtension == "app" ? u : nil
    }

    static func launchAndConnect(_ path: String) -> Int32? {
        guard let app else { return nil }
        let config = NSWorkspace.OpenConfiguration()
        config.activates = false
        NSWorkspace.shared.openApplication(at: app, configuration: config) { _, _ in }
        let deadline = Date().addingTimeInterval(20)
        while Date() < deadline {
            usleep(200_000)
            if let s = connectSocket(path) { return s }
        }
        return nil
    }

    /// Why the last connect failed, for the popup's small print.
    nonisolated(unsafe) static var lastError = ""

    static func connectSocket(_ path: String) -> Int32? {
        let s = socket(AF_UNIX, SOCK_STREAM, 0)
        guard s >= 0 else { return nil }
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        let bytes = Array(path.utf8)
        guard bytes.count < MemoryLayout.size(ofValue: addr.sun_path) else { close(s); return nil }
        withUnsafeMutableBytes(of: &addr.sun_path) { raw in
            raw.copyBytes(from: bytes)
            raw[bytes.count] = 0
        }
        let size = socklen_t(MemoryLayout<sockaddr_un>.size)
        let ok = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { connect(s, $0, size) }
        }
        guard ok == 0 else { lastError = String(cString: strerror(errno)); close(s); return nil }
        var one: Int32 = 1
        setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        return s
    }

    static func readExact(_ fd: Int32, _ count: Int) -> Data? {
        var buf = [UInt8](repeating: 0, count: count)
        var got = 0
        while got < count {
            let r = buf.withUnsafeMutableBytes { read(fd, $0.baseAddress! + got, count - got) }
            if r > 0 { got += r; continue }
            if r < 0 && errno == EINTR { continue }
            return nil
        }
        return Data(buf)
    }

    /// The app's framing (NativeFrame): 4-byte little-endian length, then the JSON.
    static func readFrame(_ fd: Int32) -> Data? {
        guard let header = readExact(fd, 4) else { return nil }
        let n = header.withUnsafeBytes { Int(UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self))) }
        guard n <= maxFrame else { return nil }
        return n == 0 ? Data() : readExact(fd, n)
    }

    static func writeFrame(_ fd: Int32, _ body: Data) -> Bool {
        guard body.count <= maxFrame else { return false }
        var n = UInt32(body.count).littleEndian
        var out = Data(bytes: &n, count: 4)
        out.append(body)
        return out.withUnsafeBytes { raw -> Bool in
            var sent = 0
            while sent < raw.count {
                let r = write(fd, raw.baseAddress! + sent, raw.count - sent)
                if r > 0 { sent += r; continue }
                if r < 0 && errno == EINTR { continue }
                return false
            }
            return true
        }
    }
}
