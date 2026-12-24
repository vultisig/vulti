// vulti-native-host: Chrome's native-messaging host for Vulti, bundled in
// Vulti.app/Contents/MacOS. It holds no keys and makes no decisions: it
// relays each length-prefixed JSON message from Chrome (stdin) to the
// running Vulti app over a Unix domain socket and the reply back (stdout),
// launching the app first if it is not running.
import Darwin
import Foundation

let maxFrame = 1 << 20

func readExact(_ fd: Int32, _ count: Int) -> Data? {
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

func writeAll(_ fd: Int32, _ data: Data) -> Bool {
    data.withUnsafeBytes { raw -> Bool in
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

/// Chrome's framing: 4-byte length in native byte order (little-endian on
/// every Mac Vulti runs on, so written as such), then the JSON.
func readFrame(_ fd: Int32) -> Data? {
    guard let header = readExact(fd, 4) else { return nil }
    let n = header.withUnsafeBytes { Int(UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self))) }
    guard n <= maxFrame else { return nil }
    return n == 0 ? Data() : readExact(fd, n)
}

@discardableResult func writeFrame(_ fd: Int32, _ body: Data) -> Bool {
    guard body.count <= maxFrame else { return false }
    var n = UInt32(body.count).littleEndian
    var out = Data(bytes: &n, count: 4)
    out.append(body)
    return writeAll(fd, out)
}

func failure(_ message: String) -> Data {
    (try? JSONSerialization.data(withJSONObject: ["ok": false, "error": message])) ?? Data("{\"ok\":false}".utf8)
}

func socketPath() -> String {
    #if DEBUG
    // Debug builds only: lets the test harness point the helper at a test socket.
    if let p = ProcessInfo.processInfo.environment["VULTI_BROWSER_SOCKET"], !p.isEmpty { return p }
    #endif
    let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    return support.appendingPathComponent("Vulti/browser.sock").path
}

func connectSocket(_ path: String) -> Int32? {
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
    guard ok == 0 else { close(s); return nil }
    var one: Int32 = 1
    setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
    return s
}

/// Vulti.app, if this helper runs from Vulti.app/Contents/MacOS.
func enclosingApp() -> URL? {
    guard let exe = Bundle.main.executableURL?.resolvingSymlinksInPath() else { return nil }
    let app = exe.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    return app.pathExtension == "app" ? app : nil
}

/// Connects to the app, launching it (in the background) if needed.
func connectToApp() -> Int32? {
    let path = socketPath()
    if let s = connectSocket(path) { return s }
    guard let app = enclosingApp() else { return nil }
    let open = Process()
    open.executableURL = URL(fileURLWithPath: "/usr/bin/open")
    open.arguments = ["-g", app.path]
    do { try open.run() } catch { return nil }
    let deadline = Date().addingTimeInterval(20)
    while Date() < deadline {
        usleep(200_000)
        if let s = connectSocket(path) { return s }
    }
    return nil
}

/// The extension asks for an agent fill on every page with a password
/// field (docs/SPEC.md 6.22), and polls a member's ask for a code (6.30):
/// never a reason to start the app.
func startsApp(_ message: Data) -> Bool {
    guard let m = try? JSONSerialization.jsonObject(with: message) as? [String: Any],
          let type = m["type"] as? String else { return true }
    return !type.hasPrefix("agent-") && type != "code-ask-status"
}

signal(SIGPIPE, SIG_IGN)
var app: Int32?
while let message = readFrame(STDIN_FILENO) {
    if app == nil { app = startsApp(message) ? connectToApp() : connectSocket(socketPath()) }
    guard let s = app else {
        writeFrame(STDOUT_FILENO, failure("Vulti app did not start"))
        continue
    }
    guard writeFrame(s, message), let reply = readFrame(s) else {
        close(s)
        app = nil
        writeFrame(STDOUT_FILENO, failure("Vulti app closed"))
        continue
    }
    writeFrame(STDOUT_FILENO, reply)
}
if let s = app { close(s) }
exit(0)
