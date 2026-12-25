// The two helpers on their own (vulti-mcp, vulti-native-host), Debug
// builds, against an app played here with no code check: ids echoed as
// sent, too much input refused, and updates of the helper's file in the
// middle of a burst of lines and two before one answer. The relays through the app's own check are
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

        /// `reading`: its input, instead of the pipe.
        init(_ helper: URL, _ environment: [String: String], reading: FileHandle? = nil) throws {
            p.executableURL = helper
            p.environment = environment.merging(["HOME": NSHomeDirectory()]) { a, _ in a }
            if let reading { p.standardInput = reading } else { p.standardInput = into }
            p.standardOutput = out
            try p.run()
            Thread.detachNewThread { [self] in
                while case let d = out.fileHandleForReading.availableData, !d.isEmpty { lock.withLock { text.append(d) } }
                ended.signal()
            }
        }

        /// From another thread: the helper answers while it reads.
        func send(_ d: Data) { Thread.detachNewThread { [into] in try? into.fileHandleForWriting.write(contentsOf: d) } }

        /// From this one, once the helper has read enough of it.
        func write(_ d: Data) throws { try into.fileHandleForWriting.write(contentsOf: d) }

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
        try await limits(URL(fileURLWithPath: mcp), URL(fileURLWithPath: host), dir)
        try await update(URL(fileURLWithPath: mcp), dir)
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

    static func limits(_ mcp: URL, _ host: URL, _ dir: URL) async throws {
        print("-- helpers: at most 1 MiB, both ways")
        let app = try App() { body in
            // Asked for a long reply, or tells how long the message was.
            body.starts(with: Data(#"{"long""#.utf8)) ? Data(repeating: 0x78, count: NativeFrame.max) : Data(#"{"n":\#(body.count)}"#.utf8)
        }
        defer { app.stop() }
        let most = NativeFrame.max
        func long(_ start: String, _ end: String, _ n: Int) -> String { start + String(repeating: "x", count: n - start.utf8.count - end.utf8.count) + end }
        let sent = [long(#"{"id":1,"p":""#, #""}"#, most), long(#"{"id":2.50,"p":""#, #""}"#, most + 1), #"{"id":3}"#,
                    long(#"{"p":""#, #"","id":4}"#, 3 * most), #"{"long":1,"id":5}"#, #"{"id":6}"#]
        let r = try Running(mcp, ["VULTI_AGENT_SOCKET": app.path]).finish(sending: Data(sent.joined(separator: "\n").utf8))
        func refused(_ id: String) -> String { #"{"jsonrpc":"2.0","id":"# + id + #","error":{"code":-32600,"message":"Message too large: 1 MiB at most"}}"# }
        let got = lines(r.out)
        check(r.clean && got.map { $0.utf8.count > 200 ? "\($0.utf8.count)" : $0 }
                == [#"{"n":\#(most)}"#, refused("2.50"), #"{"n":8}"#, refused("4"), "\(most)", #"{"n":8}"#],
              "vulti-mcp: a line of 1 MiB goes through, a longer one is refused by its id, and the next is read as usual")

        // Its id is wherever the client writes it, and the line comes in whatever pieces the pipe gives.
        let p = #"{"p":""#
        let late: [(line: String, id: String)] = [
            (long(p, #"","id":7}"#, most + 1), "7"),
            (long(p, #"","id":"a\u0041\"}" }"#, most + 1000), #""a\u0041\"}""#),
            (long(p, #"\\","\u0069d" : [1, {"id":2}] ,"x":{"id":3}}"#, 2 * most), #"[1, {"id":2}]"#),
            (long(p, #"","id":1,"id":-1e999}"#, most + 70_000), "-1e999"),
            // None of its own, or none that is one.
            (long(p, #"","x":{"id":3},"y":[{"id":4}],"z":"\"id\":5"}"#, most + 1000), "null"),
            (long(p, #"","id":null}"#, most + 1000), "null"),
            (long(p, #"","id":01}"#, most + 1000), "null"),
            (long(p, #"","id":7"#, most + 1000), "null"),
            (long(#"[{"id":1,"p":""#, #""}]"#, most + 1000), "null"),
            (long("", "", most + 1), "null"),
            // Not JSON to its end: no id can be told for sure.
            (long(#"{"id":7,"p":""#, "", most + 1000), "null"),
            (long(#"{"id":7,"p":""#, #"","x":tru}"#, most + 1000), "null"),
            (long(#"{"id":7,"p":""#, #"","x":[1}}"#, most + 1000), "null"),
            (long(#"{"id":7,"p":""#, #""} x"#, most + 1000), "null"),
            // An id is kept up to 64 KiB.
            (long(#"{"p":""#, #"","id":\#(String(repeating: "9", count: 1 << 16))}"#, most + 1000), String(repeating: "9", count: 1 << 16)),
            (long(#"{"p":""#, #"","id":\#(String(repeating: "9", count: (1 << 16) + 1))}"#, most + 1000), "null"),
        ]
        let whole = late.map { $0.line + "\n" }.joined()
        let inOne = try Running(mcp, ["VULTI_AGENT_SOCKET": app.path]).finish(sending: Data(whole.utf8))
        check(inOne.clean && lines(inOne.out) == late.map { refused($0.id) }, "a line too long is refused by its id, at the end of the line too")
        // Cut near the limit and near the end, with time for the helper to read each piece alone.
        var same = true
        for (line, id) in late {
            let d = Data((line + "\n").utf8)
            for cuts in [[most + 1], [most + 2, d.count - 4], [most / 2, d.count - 9, d.count - 6, d.count - 1]] {
                let h = try Running(mcp, ["VULTI_AGENT_SOCKET": app.path])
                var from = 0
                for to in cuts + [d.count] where to > from {
                    try h.write(d[from..<to])
                    try await Task.sleep(nanoseconds: 30_000_000)
                    from = to
                }
                let r = h.finish()
                same = same && r.clean && lines(r.out) == [refused(id)]
            }
        }
        check(same, "and by the same id however the line arrives")

        func frame(_ s: String) -> Data { var n = UInt32(s.utf8.count).littleEndian; return Data(bytes: &n, count: 4) + Data(s.utf8) }
        let h = try Running(host, ["VULTI_BROWSER_SOCKET": app.path]).finish(sending: sent.map(frame).reduce(Data(), +))
        var out = h.out, replies: [String] = []
        while out.count >= 4 {
            let n = Int(out.prefix(4).enumerated().reduce(0) { $0 | UInt32($1.element) << (8 * $1.offset) })
            let body = out.dropFirst(4).prefix(n)
            replies.append(body.count > 200 ? "\(body.count)" : String(decoding: body, as: UTF8.self))
            out = Data(out.dropFirst(4 + n))
        }
        let no = #"{"ok":false,"error":"Message too large"}"#
        check(h.clean && replies == [#"{"n":\#(most)}"#, no, #"{"n":8}"#, no, "\(most)", #"{"n":8}"#],
              "vulti-native-host: the same, with its own refusal")
        let end = try Running(host, ["VULTI_BROWSER_SOCKET": app.path]).finish(sending: Data([0xFF, 0xFF, 0xFF, 0xFF, 0x7B]))
        check(end.clean && end.out.isEmpty, "a length no browser sends ends it")
    }

    static func update(_ mcp: URL, _ dir: URL) async throws {
        print("-- helpers: an update in the middle of a burst")
        let installed = dir.appendingPathComponent("vulti-mcp")
        try FileManager.default.copyItem(at: mcp, to: installed)
        /// Another file in its place, as an app update leaves it.
        func replace() throws {
            let new = dir.appendingPathComponent("vulti-mcp.new")
            try FileManager.default.copyItem(at: mcp, to: new)
            guard rename(new.path, installed.path) == 0 else { throw StorageError(message: "rename") }
        }
        let secret = "hunter2-\(UUID().uuidString)"
        // The app goes away at these lines, each once: the helper's file is another one by then.
        let cuts = Box<Set<String>>()
        cuts.value = ["40", "41", "300"]
        let app = try App() { body in
            guard let id = RawJSON.member("id", in: body).map({ String(decoding: $0, as: UTF8.self) }) else { return Data() }
            if cuts.value?.contains(id) == true {
                cuts.value?.remove(id)
                try? replace()
                return nil
            }
            return Data(#"{"id":\#(id),"n":\#(body.count)}"#.utf8)
        }
        defer { app.stop() }
        // One write, more than any pipe holds; lines 41 and 42 are too long for an environment or a pipe.
        let sent = (0..<500).map { i in
            #"{"id":\#(i),"p":"\#(secret)\#(i == 41 || i == 42 ? String(repeating: "x", count: 900_000) : "")"}"#
        }
        let r = try Running(installed, ["VULTI_AGENT_SOCKET": app.path])
        r.send(Data((sent.joined(separator: "\n") + "\n").utf8))
        let all = await eventually(30) { lines(r.output).filter { !$0.contains("list_changed") }.count >= 500 }
        let shown = try environment(r.p.processIdentifier)
        // The client goes on after the update, and the last line has no newline.
        let end = r.finish(sending: Data(#"{"id":500}"#.utf8))
        let got = lines(end.out).filter { !$0.contains("list_changed") }
        let want = sent.enumerated().map { #"{"id":\#($0),"n":\#($1.utf8.count)}"# } + [#"{"id":500,"n":10}"#]
        check(all && end.clean && cuts.value?.isEmpty == true && got == want,
              "three updates in a burst of 500 lines: every line is answered once, in order (\(got.count) answers)")
        check(lines(end.out).count - got.count == 3, "and the client is told of new tools after each")
        check(shown.contains("VULTI_AGENT_SOCKET") && !shown.contains(secret), "no line is in the environment, where ps shows it")

        // The helper before this one handed over in the environment.
        let old = try Running(installed, ["VULTI_AGENT_SOCKET": app.path, "VULTI_MCP_SEEN": "1", "VULTI_MCP_PENDING": #"{"id":900,"p":"\#(secret)"}"#])
        let served = await eventually { lines(old.output).count >= 2 }
        let left = try environment(old.p.processIdentifier)
        let last = old.finish(sending: Data("{\"id\":901}\n".utf8))
        check(served && last.clean && lines(last.out).map { RawJSON.member("id", in: Data($0.utf8)).map { String(decoding: $0, as: UTF8.self) } } == ["900", nil, "901"],
              "an update from an older helper: its line first, then the client's")
        check(!left.contains(secret), "and it is wiped from there")

        // Two updates before one line is answered: the second helper has read all the first one had.
        let turns = Box<[String]>()
        let twice = try App() { body in
            guard let id = RawJSON.member("id", in: body).map({ String(decoding: $0, as: UTF8.self) }) else { return Data() }
            turns.value = (turns.value ?? []) + [id]
            if (turns.value ?? []).filter({ $0 == id }).count <= 2, id == "0" {
                try? replace()
                return nil
            }
            return Data(#"{"id":\#(id),"n":\#(body.count)}"#.utf8)
        }
        defer { twice.stop() }
        func answers(_ d: Data) -> [String] { lines(d).filter { !$0.contains("list_changed") } }
        let waiting = try Running(installed, ["VULTI_AGENT_SOCKET": twice.path])
        waiting.send(Data("{\"id\":0}\n".utf8))
        let alone = await eventually { !answers(waiting.output).isEmpty }
        let rest = waiting.finish(sending: Data("{\"id\":1}\n".utf8))
        check(alone && rest.clean && answers(rest.out) == [#"{"id":0,"n":8}"#, #"{"id":1,"n":8}"#],
              "two updates before one answer: it comes while the client waits, not at its next line")

        // The same with all the helper can read ahead: a file gives that in one read, a pipe does not.
        turns.value = nil
        let many = (0..<20).map { #"{"id":\#($0),"p":"\#(String(repeating: "x", count: 100_000))"}"# }
        let file = dir.appendingPathComponent("lines")
        try Data((many.joined(separator: "\n") + "\n").utf8).write(to: file)
        let full = try Running(installed, ["VULTI_AGENT_SOCKET": twice.path], reading: FileHandle(forReadingFrom: file)).finish()
        check(full.clean && answers(full.out) == many.enumerated().map { #"{"id":\#($0),"n":\#($1.utf8.count)}"# },
              "nor is a line lost when what goes over twice is as much as there can be")
    }
}
