// What Vulti's two helpers (vulti-native-host, vulti-mcp) share: frames
// read from one descriptor and written to another through memory this file
// owns, and the way to the running app's socket.
//
// The messages have passwords in them, so none becomes a Data, an Array or
// a String: Swift frees those as they are, and what they held stays in the
// freed memory. A Frame has one block of memory for the helper's whole
// life, wiped after each message. What cannot be wiped from here: the
// kernel's own pipe and socket buffers, and what the client and the app
// keep of their side.
import Darwin
import Foundation

/// The most bytes a message may have, both ways, in both helpers
/// (docs/SPEC.md 8.4): the body of a frame, or a line without its newline.
let maxFrame = 1 << 20

/// Memory at one address for the helper's whole life.
final class Bytes {
    let base: UnsafeMutableRawPointer
    let capacity: Int
    /// How many bytes from the start may hold a message's text.
    var used = 0

    init(_ capacity: Int) {
        self.capacity = capacity
        base = .allocate(byteCount: capacity, alignment: 16)
    }

    deinit { wipe(); base.deallocate() }

    /// memset_s: the compiler may not leave it out.
    func wipe() {
        if used > 0 { memset_s(base, capacity, 0, used) }
        used = 0
    }
}

/// read, tried again when a signal cut it short. 0 at the end, -1 on an error.
func readSome(_ fd: Int32, _ at: UnsafeMutableRawPointer, _ most: Int) -> Int {
    while true {
        let r = read(fd, at, most)
        if r < 0 && errno == EINTR { continue }
        return r
    }
}

func readExact(_ fd: Int32, _ at: UnsafeMutableRawPointer, _ count: Int) -> Bool {
    var got = 0
    while got < count {
        let r = readSome(fd, at + got, count - got)
        guard r > 0 else { return false }
        got += r
    }
    return true
}

func writeAll(_ fd: Int32, _ from: UnsafeRawPointer, _ count: Int) -> Bool {
    var sent = 0
    while sent < count {
        let r = write(fd, from + sent, count - sent)
        if r > 0 { sent += r; continue }
        if r < 0 && errno == EINTR { continue }
        return false
    }
    return true
}

@discardableResult func writeAll(_ fd: Int32, _ data: Data) -> Bool {
    data.withUnsafeBytes { $0.isEmpty || writeAll(fd, $0.baseAddress!, $0.count) }
}

/// One frame: a 4-byte length (little-endian, native on every Mac Vulti
/// runs on), then the body. Kept with its header, so it goes out in one
/// piece with no copy.
final class Frame {
    enum Got { case frame, tooLong, end }

    /// Room for the header, the body and a newline after it.
    private let bytes = Bytes(4 + maxFrame + 1)
    private(set) var count = 0

    var body: UnsafeRawBufferPointer { UnsafeRawBufferPointer(start: bytes.base + 4, count: count) }

    /// The next frame from `fd`. A body over `maxFrame` is read to its end
    /// and dropped, so the frame after it is still found; a length over
    /// `drain` is taken for no frame at all.
    func read(_ fd: Int32, drain: Int = 0) -> Got {
        wipe()
        guard readExact(fd, bytes.base, 4) else { return .end }
        let n = Int(UInt32(littleEndian: bytes.base.loadUnaligned(as: UInt32.self)))
        if n <= maxFrame {
            // Marked first: a body cut short is wiped too.
            bytes.used = 4 + n
            guard readExact(fd, bytes.base + 4, n) else { wipe(); return .end }
            count = n
            return .frame
        }
        guard n <= drain else { return .end }
        var left = n
        bytes.used = 4 + maxFrame
        defer { wipe() }
        while left > 0 {
            let r = readSome(fd, bytes.base + 4, min(left, maxFrame))
            guard r > 0 else { return .end }
            left -= r
        }
        return .tooLong
    }

    /// The body, from other bytes. False: too long.
    func set(_ from: UnsafeRawBufferPointer) -> Bool {
        wipe()
        guard from.count <= maxFrame else { return false }
        bytes.base.storeBytes(of: UInt32(from.count).littleEndian, as: UInt32.self)
        if let p = from.baseAddress { memcpy(bytes.base + 4, p, from.count) }
        count = from.count
        bytes.used = 4 + count
        return true
    }

    func write(_ fd: Int32) -> Bool { writeAll(fd, bytes.base, 4 + count) }

    /// The body as a line of its own.
    func writeLine(_ fd: Int32) -> Bool {
        (bytes.base + 4 + count).storeBytes(of: 0x0A, as: UInt8.self)
        return writeAll(fd, bytes.base + 4, count + 1)
    }

    func wipe() {
        bytes.wipe()
        count = 0
    }
}

/// `Vulti/<name>` in the app's Application Support. Debug builds only:
/// `variable` lets the test harness point the helper at a test socket.
func socketPath(_ name: String, variable: String) -> String {
    #if DEBUG
    if let p = ProcessInfo.processInfo.environment[variable], !p.isEmpty { return p }
    #endif
    let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
    return support.appendingPathComponent("Vulti/\(name)").path
}

func connectSocket(_ path: String) -> Int32? {
    let s = socket(AF_UNIX, SOCK_STREAM, 0)
    guard s >= 0 else { return nil }
    _ = fcntl(s, F_SETFD, FD_CLOEXEC)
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
func connectToApp(_ path: String) -> Int32? {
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
