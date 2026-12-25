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
//
// An app update replaces this file while clients keep the old helper
// running; the app then refuses it (its code no longer matches the file on
// disk). So when the app refuses or closes on a helper whose file has
// changed, the helper execs the new file in its place, keeping stdin and
// stdout, and hands it every line it has read and not answered, through a
// socket only the two hold: not the environment, which the user's other
// programs can read (`ps e`), and not a file.
//
// The app may have new tools after an update or a relaunch, and a client
// reads the list once. So when the helper reaches the app again (a second
// connection, or after an exec), it follows the reply to that first
// message with notifications/tools/list_changed, and the client asks for
// the list again; not after initialize, which a new client sends first.
//
// A line goes through memory that is wiped after it (Helpers/Relay.swift).
// One over 1 MiB is refused with an error, and the next one is read as usual.
import Darwin
import Foundation

/// The id of a line too long to keep, found as the line goes by: wherever in
/// it the id is (many clients write it last), and the same one however the
/// line is cut into reads. It follows only the strings and the depth of the
/// text; whether a member is the id, and is one, is for RawJSON.
final class PassingId {
    /// The last one the line had so far, as it was sent.
    private(set) var id: Data?

    private enum Part { case before, name, id, other, after }
    private var part = Part.before
    private var depth = 0, inString = false, escaped = false
    /// "{" and the member at hand: its name, and its value if that is the id. Wiped like the lines.
    private let kept = Bytes(maxFrame)

    func read(_ text: UnsafeRawBufferPointer) {
        for c in text where part != .after { take(c) }
    }

    private func take(_ c: UInt8) {
        if inString {
            if escaped { escaped = false } else if c == UInt8(ascii: "\\") { escaped = true } else if c == UInt8(ascii: "\"") { inString = false }
            return keep(c)
        }
        let space = c == 0x20 || c == 0x09 || c == 0x0A || c == 0x0D
        if part == .before {
            if space { return }
            guard c == UInt8(ascii: "{") else { part = .after; return }
            depth = 1
            return member()
        }
        switch c {
        case UInt8(ascii: "\""): inString = true
        case UInt8(ascii: "{"), UInt8(ascii: "["): depth += 1
        case UInt8(ascii: "}"), UInt8(ascii: "]"):
            depth -= 1
            if depth == 0 { ended(); part = .after; return }
        case UInt8(ascii: ",") where depth == 1:
            ended()
            return member()
        case UInt8(ascii: ":") where part == .name:
            part = with(":0}", { RawJSON.member("id", in: $0) != nil }) ? .id : .other
        default: if space && part == .name { return }
        }
        keep(c)
    }

    /// A member begins.
    private func member() {
        kept.wipe()
        part = .name
        keep(UInt8(ascii: "{"))
    }

    /// The member at hand is whole. The last of two ids counts, as in RawJSON.
    private func ended() {
        if part == .id { id = with("}") { text in RawJSON.requestId(text).map { Data(text[$0]) } } }
    }

    private func keep(_ c: UInt8) {
        guard part == .name || part == .id else { return }
        // Room for what `with` adds. An id longer than that is none.
        guard kept.used < kept.capacity - 3 else {
            if part == .id { id = nil }
            part = .other
            return
        }
        kept.base.storeBytes(of: c, toByteOffset: kept.used, as: UInt8.self)
        kept.used += 1
    }

    /// What is kept, with `end` after it for as long as `body` runs.
    private func with<T>(_ end: StaticString, _ body: (UnsafeRawBufferPointer) -> T) -> T {
        memcpy(kept.base + kept.used, end.utf8Start, end.utf8CodeUnitCount)
        return body(UnsafeRawBufferPointer(start: kept.base, count: kept.used + end.utf8CodeUnitCount))
    }
}

/// The client's lines, read ahead into memory that is wiped line by line.
final class Lines {
    enum Got {
        case line(UnsafeRawBufferPointer)
        /// Over `maxFrame`, and gone. Its id, if it had one.
        case tooLong(id: Data?)
        case end
    }

    private static let chunk = 1 << 16
    /// The most that is read ahead of the client: a whole line with its "\r\n", and one more read.
    private static let ahead = maxFrame + 2 + chunk
    /// One byte more, so that all an earlier helper had read fits with its end still to be seen (`handOver`).
    private let bytes = Bytes(ahead + 1)
    /// Read and not answered: `start..<end`; the line in hand ends at `next`.
    private var start = 0, end = 0, next = 0
    /// Where to read, in turn: what the helper before an exec had read, then stdin.
    private var from: [Int32]

    init(_ from: [Int32]) { self.from = from }

    /// The next line, valid until `done`.
    func read() -> Got {
        var looked = start
        while true {
            if let at = newline(after: looked) {
                next = at + 1
                return line(to: at)
            }
            looked = end
            if end - start > maxFrame + 1 { return drop() }
            if !more() {
                next = end
                return end > start ? line(to: end) : .end
            }
            looked -= moved
        }
    }

    /// Wipes the line in hand: it was answered.
    func done() {
        memset_s(bytes.base + start, bytes.capacity - start, 0, next - start)
        start = next
        if start == end { start = 0; end = 0; next = 0; bytes.used = 0 }
    }

    private func newline(after: Int) -> Int? {
        guard end > after, let p = memchr(bytes.base + after, 0x0A, end - after) else { return nil }
        return UnsafeRawPointer(p) - UnsafeRawPointer(bytes.base)
    }

    private func line(to at: Int) -> Got {
        var n = at - start
        if n > 0, bytes.base.load(fromByteOffset: at - 1, as: UInt8.self) == 0x0D { n -= 1 }
        let text = UnsafeRawBufferPointer(start: bytes.base + start, count: n)
        guard n <= maxFrame else {
            let passing = PassingId()
            passing.read(text)
            done()
            return .tooLong(id: passing.id)
        }
        return .line(text)
    }

    /// How far the last `more` moved what is kept towards the start.
    private var moved = 0

    /// Reads on. False at the end of the last of `from`.
    private func more() -> Bool {
        makeRoom()
        while !from.isEmpty { if readFirst() { return true } }
        return false
    }

    /// Moves what is kept to the start when the room after it is short.
    private func makeRoom() {
        moved = 0
        guard Self.ahead - end < Self.chunk && start > 0 else { return }
        memmove(bytes.base, bytes.base + start, end - start)
        memset_s(bytes.base + (end - start), bytes.capacity - (end - start), 0, start)
        moved = start
        end -= start
        next -= start
        start = 0
    }

    /// One read from the first of `from`, and from no other: the client may
    /// have nothing to say until it is answered. False: it was at its end, and is gone.
    private func readFirst() -> Bool {
        let fd = from[0]
        let r = readSome(fd, bytes.base + end, (fd == STDIN_FILENO ? Self.ahead : bytes.capacity) - end)
        if r > 0 {
            end += r
            bytes.used = max(bytes.used, end)
            return true
        }
        from.removeFirst()
        if fd != STDIN_FILENO { close(fd) }
        return false
    }

    /// Drops a line too long to keep, to its end.
    private func drop() -> Got {
        let passing = PassingId()
        while true {
            let at = newline(after: start)
            passing.read(UnsafeRawBufferPointer(start: bytes.base + start, count: (at ?? end) - start))
            next = at.map { $0 + 1 } ?? end
            done()
            if at != nil || !more() { return .tooLong(id: passing.id) }
        }
    }

    /// What is read and not answered, the line in hand first, in a socket
    /// for the program this process execs: held by the kernel, reachable by
    /// this process only, and at its end once it is read. nil: not possible.
    /// Never reads from the client: the line in hand waits for its answer.
    func handOver() -> Int32? {
        // What an earlier helper handed over and is not read yet goes on too; it fits, as it did there.
        while let fd = from.first, fd != STDIN_FILENO {
            makeRoom()
            guard end < bytes.capacity else { return nil }
            _ = readFirst()
        }
        var pair: [Int32] = [-1, -1]
        guard socketpair(AF_UNIX, SOCK_STREAM, 0, &pair) == 0 else { return nil }
        defer { close(pair[1]) }
        var room = Int32(bytes.capacity + 1024)
        let size = socklen_t(MemoryLayout<Int32>.size)
        setsockopt(pair[0], SOL_SOCKET, SO_RCVBUF, &room, size)
        setsockopt(pair[1], SOL_SOCKET, SO_SNDBUF, &room, size)
        // Never waits: nobody reads the other end before the exec.
        _ = fcntl(pair[1], F_SETFL, O_NONBLOCK)
        guard writeAll(pair[1], bytes.base + start, end - start) else { close(pair[0]); return nil }
        return pair[0]
    }
}

/// The helper's file as it was when this process started: an update replaces it.
func fileStamp(_ path: String) -> (ino_t, Int)? {
    var st = stat()
    guard stat(path, &st) == 0 else { return nil }
    return (st.st_ino, st.st_mtimespec.tv_sec)
}
let selfPath = Bundle.main.executablePath ?? CommandLine.arguments[0]
let startStamp = fileStamp(selfPath)
/// Set across an exec: the descriptor with the lines read and not answered (only its number).
let handoverKey = "VULTI_MCP_HANDOVER"
/// Set across an exec: the client had a session with the app before.
let seenKey = "VULTI_MCP_SEEN"
/// A helper of 0.1.12 and before hands over its one line in this variable.
let pendingKey = "VULTI_MCP_PENDING"

/// When the helper's file was replaced, runs the new one in this process
/// with every line not answered yet, the one in hand first; returns only if
/// that is not possible.
func execUpdated() {
    guard let start = startStamp, let now = fileStamp(selfPath), now != start, let fd = lines.handOver() else { return }
    setenv(handoverKey, "\(fd)", 1)
    setenv(seenKey, "1", 1)
    let argv: [UnsafeMutablePointer<CChar>?] = CommandLine.arguments.map { strdup($0) } + [nil]
    execv(selfPath, argv)
    unsetenv(handoverKey)
    unsetenv(seenKey)
    close(fd)
}

/// Where the lines come from: what the helper before an exec had read, then the client.
func sources() -> [Int32] {
    var from: [Int32] = []
    if let v = getenv(handoverKey) {
        if let fd = Int32(String(cString: v)), fd > STDERR_FILENO, fcntl(fd, F_GETFD) >= 0 {
            _ = fcntl(fd, F_SETFD, FD_CLOEXEC)
            from.append(fd)
        }
        unsetenv(handoverKey)
    }
    if let v = getenv(pendingKey) {
        let n = strlen(v)
        var pair: [Int32] = [-1, -1]
        if n <= maxFrame, socketpair(AF_UNIX, SOCK_STREAM, 0, &pair) == 0 {
            var room = Int32(maxFrame + 1024)
            let size = socklen_t(MemoryLayout<Int32>.size)
            setsockopt(pair[0], SOL_SOCKET, SO_RCVBUF, &room, size)
            setsockopt(pair[1], SOL_SOCKET, SO_SNDBUF, &room, size)
            _ = fcntl(pair[1], F_SETFL, O_NONBLOCK)
            _ = fcntl(pair[0], F_SETFD, FD_CLOEXEC)
            if writeAll(pair[1], v, n), writeAll(pair[1], "\n", 1) { from.append(pair[0]) } else { close(pair[0]) }
            close(pair[1])
        }
        // Where `ps e` reads it.
        memset_s(v, n, 0, n)
        unsetenv(pendingKey)
    }
    return from + [STDIN_FILENO]
}

signal(SIGPIPE, SIG_IGN)
let path = socketPath("agent.sock", variable: "VULTI_AGENT_SOCKET")
let lines = Lines(sources())
let reply = Frame()
var app: Int32?
/// Connections made to the app so far (an exec'd helper counts the one before).
var connections = getenv(seenKey) == nil ? 0 : 1
unsetenv(seenKey)
let listChanged = Data(#"{"jsonrpc":"2.0","method":"notifications/tools/list_changed"}"#.utf8)

func emit(_ data: Data) { writeAll(STDOUT_FILENO, data + Data([0x0A])) }

/// A JSON-RPC error; `id` as the client wrote it. The messages are fixed words.
func emitError(id: Data, _ code: Int, _ message: StaticString) {
    emit(Data(#"{"jsonrpc":"2.0","id":"#.utf8) + id + Data(#","error":{"code":\#(code),"message":"\#(message)"}}"#.utf8))
}

/// The line in hand could not be answered. The new helper answers it, after
/// an update; else that is said for a request, not for a notification.
func fail(_ line: UnsafeRawBufferPointer, _ message: StaticString) {
    // Taken first: handing over may move the line.
    let id = RawJSON.requestId(line).map { Data(line[$0]) }
    execUpdated()
    if let id { emitError(id: id, -32000, message) }
}

func serve(_ line: UnsafeRawBufferPointer) {
    if line.allSatisfy({ $0 == 0x20 || $0 == 0x09 || $0 == 0x0D }) { return }
    var again = false
    if app == nil {
        app = connectToApp(path)
        if app != nil { connections += 1; again = connections > 1 }
    }
    guard let s = app else { return fail(line, "The Vulti app did not start") }
    var length = UInt32(line.count).littleEndian
    guard writeAll(s, &length, 4), writeAll(s, line.baseAddress!, line.count), reply.read(s) == .frame else {
        reply.wipe()
        close(s)
        app = nil
        return fail(line, "The Vulti app closed")
    }
    if reply.count > 0 { _ = reply.writeLine(STDOUT_FILENO) }
    reply.wipe()
    if again && RawJSON.string("method", in: line) != "initialize" { emit(listChanged) }
}

reading: while true {
    switch lines.read() {
    case .line(let line):
        serve(line)
        lines.done()
    case .tooLong(let id):
        emitError(id: id ?? Data("null".utf8), -32600, "Message too large: 1 MiB at most")
    case .end: break reading
    }
}
if let s = app { close(s) }
exit(0)
