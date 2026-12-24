// The two helpers on their own (vulti-mcp, vulti-native-host), Debug
// builds, against an app played here with no code check: ids echoed as sent. The relays through the app's own check are
// AgentTest.relay and BrowserRelayTest.
import Darwin
import Foundation

enum HelpersTest {
    /// A Unix socket that answers each frame; nil closes the connection.
    final class App: @unchecked Sendable {
        let path: String
        private let fd: Int32
        private let lock = NSLock()
        private var got: [Data] = []
        var frames: [Data] { lock.withLock { got } }

        init(_ answer: @escaping @Sendable (Data) -> Data?) throws {
            // Short: a socket's path has 103 bytes at most.
            path = NSTemporaryDirectory() + "vh-\(UUID().uuidString.prefix(8)).sock"
            fd = socket(AF_UNIX, SOCK_STREAM, 0)
            var addr = sockaddr_un()
            addr.sun_family = sa_family_t(AF_UNIX)
            withUnsafeMutableBytes(of: &addr.sun_path) { $0.copyBytes(from: Array(path.utf8) + [0]) }
            let size = socklen_t(MemoryLayout<sockaddr_un>.size)
            let bound = withUnsafePointer(to: &addr) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, size) } }
            guard bound == 0, listen(fd, 8) == 0 else { throw StorageError(message: "test socket: \(errno)") }
            let fd = self.fd
            Thread.detachNewThread { [weak self] in
                while true {
                    let c = accept(fd, nil, nil)
                    guard c >= 0 else { return }
                    var one: Int32 = 1
                    setsockopt(c, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
                    while let body = NativeFrame.read(c) {
                        self?.lock.withLock { self?.got.append(body) }
                        guard let reply = answer(body), NativeFrame.write(c, reply) else { break }
                    }
                    close(c)
                }
            }
        }

        func stop() { close(fd); unlink(path) }
    }

    /// A helper running with pipes; what it writes is gathered as it comes.
    final class Running {
        let p = Process()
        private let into = Pipe(), out = Pipe()
        private let lock = NSLock()
        private var text = Data()
        private let ended = DispatchSemaphore(value: 0)

        init(_ helper: URL, _ environment: [String: String]) throws {
            p.executableURL = helper
            p.environment = environment.merging(["HOME": NSHomeDirectory()]) { a, _ in a }
            p.standardInput = into
            p.standardOutput = out
            try p.run()
            Thread.detachNewThread { [self] in
                while case let d = out.fileHandleForReading.availableData, !d.isEmpty { lock.withLock { text.append(d) } }
                ended.signal()
            }
        }

        /// From another thread: the helper answers while it reads.
        func send(_ d: Data) { Thread.detachNewThread { [into] in try? into.fileHandleForWriting.write(contentsOf: d) } }

        var output: Data { lock.withLock { text } }

        /// Closes its input and gives all it wrote, and how it ended.
        func finish(sending d: Data = Data()) -> (out: Data, clean: Bool) {
            Thread.detachNewThread { [into] in
                try? into.fileHandleForWriting.write(contentsOf: d)
                try? into.fileHandleForWriting.close()
            }
            let late = DispatchWorkItem { [p] in p.terminate() }
            DispatchQueue.global().asyncAfter(deadline: .now() + 60, execute: late)
            ended.wait()
            p.waitUntilExit()
            late.cancel()
            return (output, p.terminationReason == .exit && p.terminationStatus == 0)
        }
    }

    static func lines(_ d: Data) -> [String] { String(decoding: d, as: UTF8.self).split(separator: "\n").map(String.init) }

    /// What `ps e` shows any program of the same user about a process.
    static func environment(_ pid: Int32) throws -> String {
        let ps = Process(), out = Pipe()
        ps.executableURL = URL(fileURLWithPath: "/bin/ps")
        ps.arguments = ["eww", "-o", "command", "-p", "\(pid)"]
        ps.standardOutput = out
        try ps.run()
        let d = out.fileHandleForReading.readDataToEndOfFile()
        ps.waitUntilExit()
        return String(decoding: d, as: UTF8.self)
    }

    static func run(mcp: String, host: String, dir: URL) async throws {
        try await ids(URL(fileURLWithPath: mcp), dir)
    }

    static func ids(_ mcp: URL, _ dir: URL) async throws {
        print("-- helpers: ids come back as they were sent")
        let app = try App() { _ in nil }
        defer { app.stop() }
        let ids = ["7", "-1e999", "1e999", "123456789012345678901234567890", "0.1000", "1.0", "-0", "1E+2",
                   #""a\u0041\/\"""#, #""é""#, #"[1, {"id":2}]"#, "true"]
        var sent = ids.map { #"{"jsonrpc":"2.0","params":{"id":"inner"},"id": "# + $0 + #" ,"method":"ping"}"# }
        sent += [#"{"method":"notifications/x"}"#, #"{"id":null,"method":"x"}"#, #"{"id":01}"#, "not json", "  "]
        let r = try Running(mcp, ["VULTI_AGENT_SOCKET": app.path]).finish(sending: Data((sent.joined(separator: "\n") + "\r\n").utf8))
        let want = ids.map { #"{"jsonrpc":"2.0","id":"# + $0 + #","error":{"code":-32000,"message":"The Vulti app closed"}}"# }
        check(r.clean, "the helper ends by itself, whatever the ids")
        check(lines(r.out) == want, "each id comes back byte for byte; no answer to what has none")
    }
}
