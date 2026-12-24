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
// stdout, and hands it the line it could not send.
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

/// The client's lines, read ahead into memory that is wiped line by line.
final class Lines {
    enum Got {
        case line(UnsafeRawBufferPointer)
        /// Over `maxFrame`, and gone. Its id, when it was near enough to the start to be found.
        case tooLong(id: Data?)
        case end
    }

    private static let chunk = 1 << 16
    /// A whole line with its "\r\n", and one more read.
    private let bytes = Bytes(maxFrame + 2 + chunk)
    /// Read and not answered: `start..<end`; the line in hand ends at `next`.
    private var start = 0, end = 0, next = 0
    /// Where to read, in turn.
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
            let id = idOf(text)
            done()
            return .tooLong(id: id)
        }
        return .line(text)
    }

    /// How far the last `more` moved what is kept towards the start.
    private var moved = 0

    /// Reads on. False at the end of the last of `from`.
    private func more() -> Bool {
        moved = 0
        if bytes.capacity - end < Self.chunk && start > 0 {
            memmove(bytes.base, bytes.base + start, end - start)
            memset_s(bytes.base + (end - start), bytes.capacity - (end - start), 0, start)
            moved = start
            end -= start
            start = 0
        }
        while let fd = from.first {
            let r = readSome(fd, bytes.base + end, bytes.capacity - end)
            if r > 0 {
                end += r
                bytes.used = max(bytes.used, end)
                return true
            }
            from.removeFirst()
            if fd != STDIN_FILENO { close(fd) }
        }
        return false
    }

    /// Drops the rest of a line too long to keep.
    private func drop() -> Got {
        let id = idOf(UnsafeRawBufferPointer(start: bytes.base + start, count: end - start))
        while true {
            let at = newline(after: start)
            next = at.map { $0 + 1 } ?? end
            done()
            if at != nil || !more() { return .tooLong(id: id) }
        }
    }

    private func idOf(_ text: UnsafeRawBufferPointer) -> Data? {
        RawJSON.requestId(text, cut: true).map { Data(text[$0]) }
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
let pendingKey = "VULTI_MCP_PENDING"
/// Set across an exec: the client had a session with the app before.
let seenKey = "VULTI_MCP_SEEN"

/// When the helper's file was replaced, runs the new one in this process
/// with `line` to send first; returns only if that is not possible.
func execUpdated(sending line: UnsafeRawBufferPointer) {
    guard let start = startStamp, let now = fileStamp(selfPath), now != start else { return }
    setenv(pendingKey, String(decoding: line, as: UTF8.self), 1)
    setenv(seenKey, "1", 1)
    let argv: [UnsafeMutablePointer<CChar>?] = CommandLine.arguments.map { strdup($0) } + [nil]
    execv(selfPath, argv)
    unsetenv(pendingKey)
}

signal(SIGPIPE, SIG_IGN)
let path = socketPath("agent.sock", variable: "VULTI_AGENT_SOCKET")
let lines = Lines([STDIN_FILENO])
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
    execUpdated(sending: line)
    if let id = RawJSON.requestId(line) { emitError(id: Data(line[id]), -32000, message) }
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

if let pending = getenv(pendingKey) {
    let line = Data(bytes: pending, count: strlen(pending))
    unsetenv(pendingKey)
    line.withUnsafeBytes { serve($0) }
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
