// The browser relay end to end: the real helper executable, spoken to in
// Chrome's framing on stdin/stdout, relaying to a BrowserBridge served by
// this process (with test actions instead of the app).
import Foundation

private struct TestActions: BrowserActions {
    func query(host: String) async -> Result<[Credential], BrowserFailure> {
        host == "bank.com" ? .success([Credential(username: "alice", password: "pw")]) : .success([])
    }
    func save(host: String, username: String, password: String, url: String) async -> Result<Bool, BrowserFailure> {
        username == "cancel" ? .failure(BrowserFailure("Not saved")) : .success(true)
    }
    func agentFill(host: String) async -> AgentFill? {
        AgentFill(rotation: "r", form: "change", username: "alice", current: "old", new: "new", code: nil)
    }
}

enum BrowserRelayTest {
    /// Runs the helper once with `messages`, returns its replies.
    static func talk(_ helper: URL, socket: String, _ messages: [JSON]) throws -> [JSON] {
        let p = Process()
        p.executableURL = helper
        p.arguments = ["chrome-extension://lpoabbcehnneneflmhfkmfahdhieedgm/"]
        p.environment = ["VULTI_BROWSER_SOCKET": socket, "HOME": NSHomeDirectory()]
        p.currentDirectoryURL = URL(fileURLWithPath: FileManager.default.currentDirectoryPath)
        let inPipe = Pipe(), outPipe = Pipe()
        p.standardInput = inPipe
        p.standardOutput = outPipe
        try p.run()
        var replies: [JSON] = []
        for m in messages {
            let body = try Wire.json(m)
            var n = UInt32(body.count).littleEndian // Chrome: native byte order
            inPipe.fileHandleForWriting.write(Data(bytes: &n, count: 4) + body)
            let fd = outPipe.fileHandleForReading.fileDescriptor
            guard let reply = NativeFrame.read(fd) else { break }
            replies.append(try Wire.parse(reply))
        }
        try inPipe.fileHandleForWriting.close()
        p.waitUntilExit()
        return replies
    }

    static func run(helper path: String, dir: URL) async throws {
        // Only a debug build's helper goes to the test socket (VULTI_BROWSER_SOCKET); an installed
        // app's is a release build and would carry these messages to the user's own app.
        guard !URL(fileURLWithPath: path).resolvingSymlinksInPath().path.hasPrefix("/Applications/") else {
            print("FAIL  --relay takes a debug build's vulti-native-host, never the installed app's")
            exit(1)
        }
        print("-- browser relay through \(URL(fileURLWithPath: path).lastPathComponent)")
        let helper = URL(fileURLWithPath: path)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // Relative to the test directory: temp paths exceed sun_path's 104 bytes.
        FileManager.default.changeCurrentDirectoryPath(dir.path)
        let socket = "b.sock"
        // The team that signed the helper (Local.xcconfig); a helper signed by
        // no team is only checked by path, as in an ad-hoc build of the app.
        let team = signingTeam(of: helper)
        let bridge = BrowserBridge(path: socket,
                                   check: PeerCheck(executable: helper, identifier: "org.vulti.native-host", teamId: team),
                                   actions: TestActions())
        try bridge.start()
        defer { bridge.stop() }
        let r = try talk(helper, socket: socket, [
            ["type": "status"],
            ["type": "query", "host": "bank.com"],
            ["type": "query", "host": "other.org"],
            ["type": "save", "host": "bank.com", "username": "bob", "password": "x"],
            ["type": "save", "host": "bank.com", "username": "cancel", "password": "x"],
            ["type": "save", "host": "bank.com", "username": "bob", "password": ""],
            ["type": "nope"],
            ["type": "agent-fill", "host": "bank.com"],
            ["type": "agent-sites", "hosts": ["a.gob.mx", "www.bbc.co.uk", "x.github.io", "a_b.com"]],
        ])
        check(r.count == 9, "helper relays every message and answers in order (\(r.count) replies)")
        check(r[0]["ok"] as? Bool == true && r[0]["dev"] == nil, "status: ok, not the dev host")
        let creds = r[1]["credentials"] as? [[String: String]]
        check(creds == [["username": "alice", "password": "pw"]], "query returns the credentials")
        check((r[2]["credentials"] as? [Any])?.isEmpty == true, "query with no login returns none")
        check(r[3]["ok"] as? Bool == true && r[3]["locked"] as? Bool == true, "save answers ok, locked")
        check(r[4]["ok"] as? Bool == false && r[4]["error"] as? String == "Not saved", "a cancelled save answers an error")
        check(r[5]["ok"] as? Bool == false, "empty password refused")
        check(r[6]["error"] as? String == "unrecognised request", "unknown type refused")
        // This process started the helper, and it is no browser.
        check(r[7]["ok"] as? Bool == true && r[7]["fill"] is NSNull, "an agent's fill is not given to a helper no browser started")
        let sites = r[8]["sites"] as? [Any]
        check(sites?.count == 4 && sites?.prefix(3).compactMap { $0 as? String } == ["a.gob.mx", "bbc.co.uk", "x.github.io"] && sites?.last is NSNull,
              "the site of each host, by the public suffix list")

        // A helper inside a bundle (the Safari extension) is found at its bundle, not at its program.
        let appex = dir.appendingPathComponent("H.appex")
        let inside = appex.appendingPathComponent("Contents/MacOS/H")
        try? FileManager.default.removeItem(at: appex)
        try FileManager.default.createDirectory(at: inside.deletingLastPathComponent(), withIntermediateDirectories: true)
        try FileManager.default.copyItem(at: helper, to: inside)
        try Data("<?xml version=\"1.0\" encoding=\"UTF-8\"?><plist version=\"1.0\"><dict><key>CFBundleExecutable</key><string>H</string><key>CFBundleIdentifier</key><string>test.h</string></dict></plist>".utf8)
            .write(to: appex.appendingPathComponent("Contents/Info.plist"))
        check(PeerCheck.same(appex, inside), "a helper inside a bundle is known by its bundle")
        check(!PeerCheck.same(appex, helper) && !PeerCheck.same(dir, inside), "and not another program, nor a folder that is no bundle")

        // A copy of the same signed helper elsewhere is not the bundled helper.
        let copy = dir.appendingPathComponent("vulti-native-host")
        try? FileManager.default.removeItem(at: copy)
        try FileManager.default.copyItem(at: helper, to: copy)
        let r2 = try talk(copy, socket: socket, [["type": "status"]])
        check(r2.first?["ok"] as? Bool == false, "the app refuses a helper at another path: \(r2.first?["error"] ?? "-")")

        // The right path but the wrong team.
        let strict = BrowserBridge(path: socket + "2",
                                   check: PeerCheck(executable: helper, identifier: "org.vulti.native-host", teamId: "AAAAAAAAAA"),
                                   actions: TestActions())
        try strict.start()
        defer { strict.stop() }
        let r3 = try talk(helper, socket: socket + "2", [["type": "status"]])
        check(r3.first?["ok"] as? Bool == false, "the app refuses a helper signed by another team")
    }
}

/// The team in the signature of the code at `url`, nil if it has none.
func signingTeam(of url: URL) -> String? {
    var code: SecStaticCode?
    var info: CFDictionary?
    guard SecStaticCodeCreateWithPath(url as CFURL, [], &code) == errSecSuccess, let code,
          SecCodeCopySigningInformation(code, SecCSFlags(rawValue: kSecCSSigningInformation), &info) == errSecSuccess,
          let dict = info as? [String: Any] else { return nil }
    return dict[kSecCodeInfoTeamIdentifier as String] as? String
}
