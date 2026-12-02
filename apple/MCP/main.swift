// vulti-mcp: Vulti's MCP server for AI agents (docs/SPEC.md 6.22), bundled
// in Vulti.app/Contents/MacOS. An MCP client starts it over stdio:
//
//   { "command": "/Applications/Vulti.app/Contents/MacOS/vulti-mcp" }
//
// Like vulti-native-host, it holds no keys and makes no decisions: each
// JSON-RPC line from the client (stdin) goes to the running Vulti app over
// a Unix domain socket as one frame (4-byte little-endian length, then the
// JSON), and the app's reply frame comes back as one line on stdout; an
// empty reply frame (a notification's) writes nothing. The app answers the
// MCP protocol itself (Shared/Core/AgentMCP.swift) and accepts this socket
// only from this helper, at its place in the app bundle, signed as the app.
// It launches the app (in the background) if it is not running.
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

func readFrame(_ fd: Int32) -> Data? {
    guard let header = readExact(fd, 4) else { return nil }
    let n = header.withUnsafeBytes { Int(UInt32(littleEndian: $0.loadUnaligned(as: UInt32.self))) }
    guard n <= maxFrame else { return nil }
    return n == 0 ? Data() : readExact(fd, n)
}

func writeFrame(_ fd: Int32, _ body: Data) -> Bool {
    guard body.count <= maxFrame else { return false }
    var n = UInt32(body.count).littleEndian
    var out = Data(bytes: &n, count: 4)
    out.append(body)
    return writeAll(fd, out)
}

/// A JSON-RPC error for request `line`, or nil when it was a notification.
func failure(for line: Data, _ message: String) -> Data? {
    guard let msg = try? JSONSerialization.jsonObject(with: line) as? [String: Any],
          let id = msg["id"], !(id is NSNull) else { return nil }
    let reply: [String: Any] = ["jsonrpc": "2.0", "id": id, "error": ["code": -32000, "message": message]]
    return try? JSONSerialization.data(withJSONObject: reply)
}

func socketPath() -> String {
    #if DEBUG
    // Debug builds only: lets the test harness point the helper at a test socket.
    if let p = ProcessInfo.processInfo.environment["VULTI_AGENT_SOCKET"], !p.isEmpty { return p }
    #endif
    let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    return support.appendingPathComponent("Vulti/agent.sock").path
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

func enclosingApp() -> URL? {
    guard let exe = Bundle.main.executableURL?.resolvingSymlinksInPath() else { return nil }
    let app = exe.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    return app.pathExtension == "app" ? app : nil
}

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

func emit(_ data: Data) {
    _ = writeAll(STDOUT_FILENO, data + Data([0x0A]))
}

signal(SIGPIPE, SIG_IGN)
var app: Int32?
while let text = readLine(strippingNewline: true) {
    let line = Data(text.utf8)
    guard !text.trimmingCharacters(in: .whitespaces).isEmpty else { continue }
    if app == nil { app = connectToApp() }
    guard let s = app else {
        if let e = failure(for: line, "The Vulti app did not start") { emit(e) }
        continue
    }
    guard writeFrame(s, line), let reply = readFrame(s) else {
        close(s)
        app = nil
        if let e = failure(for: line, "The Vulti app closed") { emit(e) }
        continue
    }
    if !reply.isEmpty { emit(reply) }
}
if let s = app { close(s) }
exit(0)
