// vulti-native-host: Chrome's native-messaging host for Vulti, bundled in
// Vulti.app/Contents/MacOS. It holds no keys and makes no decisions: it
// relays each length-prefixed JSON message from Chrome (stdin) to the
// running Vulti app over a Unix domain socket and the reply back (stdout),
// launching the app first if it is not running. A message goes through
// memory that is wiped after it (Helpers/Relay.swift). One over 1 MiB is
// refused, and the next one is read as usual.
import Darwin
import Foundation

/// The most Chrome sends to a native host in one message: a longer length is no frame.
let maxChrome = 64 << 20

/// The messages are fixed words.
func refuse(_ message: StaticString) {
    let sent = Data("{\"ok\":false,\"error\":\"\(message)\"}".utf8).withUnsafeBytes { reply.set($0) }
    if sent { _ = reply.write(STDOUT_FILENO) }
    reply.wipe()
}

/// The extension asks for an agent fill on every page with a password
/// field (docs/SPEC.md 6.22), and polls a member's ask for a code (6.30):
/// never a reason to start the app.
func startsApp(_ message: UnsafeRawBufferPointer) -> Bool {
    guard let type = RawJSON.string("type", in: message) else { return true }
    return !type.hasPrefix("agent-") && type != "code-ask-status"
}

signal(SIGPIPE, SIG_IGN)
let path = socketPath("browser.sock", variable: "VULTI_BROWSER_SOCKET")
let message = Frame(), reply = Frame()
var app: Int32?
reading: while true {
    switch message.read(STDIN_FILENO, drain: maxChrome) {
    case .end: break reading
    case .tooLong:
        refuse("Message too large")
        continue
    case .frame: break
    }
    if app == nil { app = startsApp(message.body) ? connectToApp(path) : connectSocket(path) }
    guard let s = app else {
        message.wipe()
        refuse("Vulti app did not start")
        continue
    }
    let answered = message.write(s) && reply.read(s) == .frame
    message.wipe()
    guard answered else {
        close(s)
        app = nil
        refuse("Vulti app closed")
        continue
    }
    _ = reply.write(STDOUT_FILENO)
    reply.wipe()
}
if let s = app { close(s) }
exit(0)
