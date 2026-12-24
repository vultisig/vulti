// The SSH agent end to end (docs/SPEC.md 6.31): the real ssh-add,
// ssh-keygen and, where it will start, sshd, against an SshAgentSocket
// served by this process. Two keys: one in this device (a software key
// here, so nothing prompts) and one that two devices' shares sign with
// together. OpenSSH checks every signature; nothing here does.
import Foundation

enum SshAgentTest {
    struct Ran {
        let status: Int32
        let out: String
        let err: String
    }

    /// Runs `tool` in `dir` with the agent's socket, waits, returns what it printed.
    static func run(_ tool: String, _ args: [String], dir: URL, socket: String?, input: Data? = nil) throws -> Ran {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: tool)
        p.arguments = args
        var env = ["HOME": NSHomeDirectory(), "PATH": "/usr/bin:/bin"]
        if let socket { env["SSH_AUTH_SOCK"] = socket }
        p.environment = env
        p.currentDirectoryURL = dir
        let inPipe = Pipe(), outPipe = Pipe(), errPipe = Pipe()
        p.standardInput = inPipe
        p.standardOutput = outPipe
        p.standardError = errPipe
        try p.run()
        if let input { inPipe.fileHandleForWriting.write(input) }
        try inPipe.fileHandleForWriting.close()
        let out = outPipe.fileHandleForReading.readDataToEndOfFile()
        let err = errPipe.fileHandleForReading.readDataToEndOfFile()
        p.waitUntilExit()
        return Ran(status: p.terminationStatus, out: String(decoding: out, as: UTF8.self),
                   err: String(decoding: err, as: UTF8.self))
    }

    private final class Asks: @unchecked Sendable {
        private let lock = NSLock()
        private var all: [SshAsk] = []
        func add(_ a: SshAsk) { lock.withLock { all.append(a) } }
        func take() -> [SshAsk] { lock.withLock { defer { all = [] }; return all } }
    }

    static func run(dir: URL) async throws {
        print("-- ssh agent with the real ssh tools")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        // Relative to the test directory: temp paths exceed sun_path's 104 bytes.
        FileManager.default.changeCurrentDirectoryPath(dir.path)

        // Three devices' shares of a new vault: each has a share of the signing root.
        let ids: [UInt8] = [1, 2, 3]
        let ctx = Wire.random(16)
        let sessions = try ids.map { try SetupSession(deviceId: $0, context: ctx) }
        let dealings = try sessions.map { try $0.dealing() }
        let shares = try ids.map { me in
            try sessions[Int(me) - 1].finalize(dealings: dealings, sharesForMe: Dictionary(uniqueKeysWithValues:
                try zip(ids, sessions).map { ($0.0, try $0.1.shareFor(recipient: me)) }))
        }
        check(shares.allSatisfy { $0.hasSigningRoot() }, "a new vault's shares each hold a share of the signing root")

        // A key two devices sign with, and a key in this device.
        let made = try shares[0].sshNewKey()
        let coSigned = SshListedKey(blob: made.publicKey, name: "work", signer: sshSignerTwo(), keyId: made.keyId)
        let secrets = MemorySecrets()
        let device = try SshDeviceKeys.create(secrets, hardware: false)
        let own = SshListedKey(blob: device.blob, name: "this-mac", signer: SshListedKey.deviceSigner(1), keyId: nil)
        check(SshDeviceKeys.load(secrets, blob: device.blob) != nil && SshDeviceKeys.load(secrets, blob: made.publicKey) == nil,
              "a device key is found again by its public key, and only it")

        SshKeyList.save([own, coSigned], dir: dir)
        check(SshKeyList.load(dir) == [own, coSigned], "the list of public keys is kept beside the store")
        let listed = try String(contentsOf: SshKeyList.url(dir), encoding: .utf8)
        check(!listed.contains("private"), "the list holds public keys only")

        // Devices 1 (the Mac ssh runs on) and 3 (the phone) are both locked:
        // each signs with its share of the root alone, kept sealed to its
        // quick key beside its quick store. In this one process they share
        // SshAsks; the user check's reason says whose share is wanted.
        let macAuth = CountingAuth(), phoneAuth = CountingAuth()
        let mac = QuickTier(url: dir.appendingPathComponent("mac/quick.bin"), key: SoftwareQuickKey(), auth: macAuth)
        let phone = QuickTier(url: dir.appendingPathComponent("phone/quick.bin"), key: SoftwareQuickKey(), auth: phoneAuth)
        let none = await mac.hasSshShare
        check(!none, "a device that never unlocked has no share to sign with")
        await mac.keepSshShare(shares[0])
        await phone.keepSshShare(shares[2])
        let kept = [await mac.hasSshShare, await phone.hasSshShare]
        check(kept == [true, true], "an unlock keeps the device's share of the signing root")
        SshAsks.shared.useKeys { SshKeyList.load(dir) }
        SshAsks.shared.useShare { reason in
            try await (reason.hasSuffix("for Mac-1") ? phone : mac).sshShare(reason: reason)
        }
        // The session between them: every message as JSON bytes, as on the wire.
        let wire = Wired()
        let session = CodePieces.shared.register(send: { m in
            guard let d = try? JSONSerialization.data(withJSONObject: m), let j = try? JSONSerialization.jsonObject(with: d) as? JSON else { return }
            wire.add(j)
            CodePieces.shared.handle(j) { _ in }
        }, isOpen: { true })
        defer { CodePieces.shared.unregister(session) }
        let phoneAsks = PhoneAsks()
        SshAsks.shared.onAsk({ ask in
            phoneAsks.add(ask)
            let choice = phoneAsks.choice
            Task { await SshAsks.shared.answer(ask.id, choice, me: 3) }
        }, gone: { _ in })

        let asks = Asks()
        let declining = Declining()
        let agent = SshAgent(keys: { SshKeyList.load(dir) }) { ask, data in
            asks.add(ask)
            if declining.on { return nil }
            if ask.key.isCoSigned {
                // What crosses: the key id, the bytes, the asker's id and its commitment.
                return await SshAsks.shared.sign(ask, data, me: 1, name: "Mac-1")
            }
            guard let key = SshDeviceKeys.load(secrets, blob: ask.key.blob),
                  let der = try? key.sign(data, grant: AuthGrant(context: nil)) else { return nil }
            return try? sshDeviceSignature(der: der)
        }
        let socket = "ssh.sock"
        let server = SshAgentSocket(path: socket, agent: agent)
        try server.start()
        defer { server.stop() }

        // ssh-add -L: the list, with no ask.
        let list = try run("/usr/bin/ssh-add", ["-L"], dir: dir, socket: socket)
        let ownLine = try sshAuthorizedKey(blob: own.blob, comment: own.name)
        let coLine = try sshAuthorizedKey(blob: coSigned.blob, comment: coSigned.name)
        check(list.status == 0 && list.out.split(separator: "\n").map(String.init) == [ownLine, coLine],
              "ssh-add lists both keys as Vulti writes them: \(list.out)\(list.err)")
        check(ownLine.hasPrefix("ecdsa-sha2-nistp256 ") && coLine.hasPrefix("ssh-ed25519 "),
              "a device key is ECDSA P-256 and a co-signed key Ed25519")
        check(asks.take().isEmpty, "listing the keys asks nothing")

        // What an unlock lists from the vault's items: keys this device
        // signs with, not a pasted key and not another device's.
        let items = [
            Items.new(kind: "ssh", title: "", fields: ["public_key": ownLine, sshSignerField(): SshListedKey.deviceSigner(1)], notes: ""),
            Items.new(kind: "ssh", title: "", fields: ["public_key": coLine, sshSignerField(): sshSignerTwo(),
                                                       sshKeyIdField(): made.keyId.hex], notes: ""),
            Items.new(kind: "ssh", title: "", fields: ["public_key": ownLine, sshSignerField(): SshListedKey.deviceSigner(2)], notes: ""),
            Items.new(kind: "ssh", title: "", fields: ["public_key": coLine, "private_key": "pasted"], notes: ""),
            Items.new(kind: "ssh", title: "", fields: ["public_key": coLine, sshSignerField(): sshSignerTwo()], notes: ""),
        ]
        check(SshKeyList.keys(in: items, me: 1) == [own, coSigned],
              "an unlock lists this device's keys and co-signed keys, not a pasted key, another device's or one with no id")

        // ssh-keygen -Y sign / verify: what git does to sign a commit.
        try Data("tree 4b825dc\nauthor me\n\nA commit\n".utf8).write(to: dir.appendingPathComponent("msg"))
        for (name, line) in [("own", ownLine), ("co", coLine)] {
            try Data((line + "\n").utf8).write(to: dir.appendingPathComponent("\(name).pub"))
            try Data("me@vulti \(line)\n".utf8).write(to: dir.appendingPathComponent("\(name).allowed"))
            try? FileManager.default.removeItem(at: dir.appendingPathComponent("msg.sig"))
            let signed = try run("/usr/bin/ssh-keygen", ["-Y", "sign", "-f", "\(name).pub", "-n", "git", "msg"],
                                 dir: dir, socket: socket)
            check(signed.status == 0, "ssh-keygen signs with the \(name) key through the agent: \(signed.err)")
            let msg = try Data(contentsOf: dir.appendingPathComponent("msg"))
            let verified = try run("/usr/bin/ssh-keygen",
                                   ["-Y", "verify", "-f", "\(name).allowed", "-I", "me@vulti", "-n", "git", "-s", "msg.sig"],
                                   dir: dir, socket: nil, input: msg)
            check(verified.status == 0, "OpenSSH verifies the \(name) key's signature: \(verified.out)\(verified.err)")
            let other = try run("/usr/bin/ssh-keygen",
                                ["-Y", "verify", "-f", "\(name).allowed", "-I", "me@vulti", "-n", "git", "-s", "msg.sig"],
                                dir: dir, socket: nil, input: msg + Data("x".utf8))
            check(other.status != 0, "and not over other bytes")
            let asked = asks.take()
            check(asked.count == 1 && asked[0].request == .signature(namespace: "git") && asked[0].what == "sign a git commit"
                  && asked[0].program.hasPrefix("ssh-keygen"),
                  "the ask says what it is and who asked: \(asked.map { "\($0.what) by \($0.program)" })")
        }

        // The co-signed signature above went as an ask and an answer.
        let first = phoneAsks.take()
        check(first.count == 1 && first[0].device == "Mac-1" && first[0].from == 1 && first[0].what == "sign a git commit"
              && first[0].program.hasPrefix("ssh-keygen") && first[0].key.name == "work",
              "the other device is asked once, and told what, which key, which program and which device")
        check(macAuth.count == 1 && phoneAuth.count == 1, "one user check on each device per signature")
        let sent = wire.take()
        check(sent.map(\.t) == ["ssh_ask", "ssh_signed", "ssh_done"], "ssh_ask, ssh_signed, ssh_done: \(sent.map(\.t))")
        let text = String(decoding: (try? JSONSerialization.data(withJSONObject: sent)) ?? Data(), as: UTF8.self)
        check(!text.contains("\"share\"") && sent[0]["key_id"] as? String == made.keyId.hex,
              "the ask names the key by its id and carries no share")

        func signCo() throws -> Bool {
            try? FileManager.default.removeItem(at: dir.appendingPathComponent("msg.sig"))
            let r = try run("/usr/bin/ssh-keygen", ["-Y", "sign", "-f", "co.pub", "-n", "git", "msg"], dir: dir, socket: socket)
            guard r.status == 0 else { return false }
            let msg = try Data(contentsOf: dir.appendingPathComponent("msg"))
            return try run("/usr/bin/ssh-keygen", ["-Y", "verify", "-f", "co.allowed", "-I", "me@vulti", "-n", "git", "-s", "msg.sig"],
                           dir: dir, socket: nil, input: msg).status == 0
        }

        // Allow for 15 minutes: the next asks for that key and device are answered with no tap.
        phoneAsks.choice = .allow
        let allowedOne = try signCo()
        check(allowedOne && phoneAsks.take().count == 1, "Allow for 15 minutes signs the ask it was given for")
        let before = phoneAuth.count
        let again = [try signCo(), try signCo()]
        check(again == [true, true], "under the allowance the key signs again")
        let under = SshAsks.shared.allowances
        check(phoneAsks.take().isEmpty && phoneAuth.count == before && under.count == 1 && under[0].count == 3
              && under[0].device == "Mac-1" && under[0].keyName == "work",
              "with no ask and no user check there, and the banner counts them: \(under)")
        check(macAuth.count == 4, "the asking device still checks the user each time: \(macAuth.count)")
        SshAsks.shared.endAllowances(under[0].id)
        phoneAsks.choice = .once
        let ended = SshAsks.shared.allowances.isEmpty
        let afterEnd = try signCo()
        check(ended && afterEnd && phoneAsks.take().count == 1, "End: the next ask shows again")

        // Declined there, or the user check refused there: nothing is signed.
        phoneAsks.choice = .decline
        _ = wire.take()
        let declined = try signCo()
        check(!declined && wire.take().map(\.t) == ["ssh_ask", "ssh_declined", "ssh_done"], "Decline on the other device fails the tool")
        phoneAsks.choice = .once
        phoneAuth.refuse = true
        let refusedThere = try signCo()
        check(!refusedThere, "and so does refusing its user check")
        phoneAuth.refuse = false
        // Refused here: the other device is never asked.
        _ = phoneAsks.take()
        macAuth.refuse = true
        let refusedHere = try signCo()
        check(!refusedHere && phoneAsks.take().isEmpty, "refusing the user check here asks no other device")
        macAuth.refuse = false
        // An ask for bytes that are no SSH request, or for a key this device does not list, shows nothing.
        var forged = sent[0]
        forged["id"] = "forged-1"
        forged["data"] = Wire.b64(Data("pay mallory".utf8))
        SshAsks.shared.handle(forged)
        forged = sent[0]
        forged["id"] = "forged-2"
        forged["key_id"] = Data(repeating: 7, count: 16).hex
        SshAsks.shared.handle(forged)
        // The same ask sent again shows no second sheet.
        SshAsks.shared.handle(sent[0])
        SshAsks.shared.handle(sent[0])
        try await Task.sleep(nanoseconds: 200_000_000)
        check(phoneAsks.take().count <= 1, "a forged ask shows nothing, and an ask sent twice shows once")
        _ = asks.take()
        _ = wire.take()

        // Two vaults on a device: an ask is of the vault its key is in.
        let vaultA = "aaaaaaaaaaaaaaaa", vaultB = "bbbbbbbbbbbbbbbb"
        SshAsks.shared.useMarks { $0 == 0 ? vaultA : vaultB }
        var elsewhere = sent[0]
        elsewhere["id"] = "other-vault"
        elsewhere["mark"] = vaultB
        SshAsks.shared.handle(elsewhere)
        try await Task.sleep(nanoseconds: 200_000_000)
        check(phoneAsks.take().isEmpty, "an ask that names another vault than its key's shows nothing")
        _ = wire.take()
        let marked = try signCo()
        let markedWire = wire.take()
        check(marked && markedWire.map(\.t) == ["ssh_ask", "ssh_signed", "ssh_done"]
              && markedWire.allSatisfy { $0["mark"] as? String == vaultA },
              "an ask and its answers carry the mark of the key's vault (\(markedWire.map { $0["mark"] as? String ?? "none" }))")
        SshAsks.shared.useMarks(nil)
        // The list is the device's: each home's keys are replaced alone.
        let listDir = dir.appendingPathComponent("two-homes")
        try FileManager.default.createDirectory(at: listDir, withIntermediateDirectories: true)
        SshKeyList.save([own], home: 0, mark: "aa", dir: listDir)
        SshKeyList.save([coSigned], home: 1, mark: "bb", dir: listDir)
        check(SshKeyList.load(listDir).map(\.homeNumber) == [0, 1] && SshKeyList.load(listDir).map(\.name) == ["this-mac", "work"],
              "the key list holds both homes' keys, each with its home")
        SshKeyList.save([], home: 0, mark: "aa", dir: listDir)
        check(SshKeyList.load(listDir).map(\.name) == ["work"], "an unlock replaces its own home's keys only")
        SshKeyList.save([own], home: 0, mark: "aa", dir: listDir)
        // P-G: a key is its vault's, not its home number's: another vault under that number is never offered it.
        check(SshKeyList.load(listDir, active: 0, mark: "aa").map(\.name) == ["this-mac"]
              && SshKeyList.load(listDir, active: 0, mark: "cc").isEmpty && SshKeyList.load(listDir, active: 0, mark: nil).isEmpty,
              "a key listed for the vault that had a home's number is not offered for another vault made under it")
        SshKeyList.clear(home: 0, dir: listDir)
        check(SshKeyList.load(listDir).map(\.name) == ["work"] && SshKeyList.load(listDir).map(\.homeNumber) == [1],
              "Delete vault takes its keys from the list; the other home's stay with its number")
        SshKeyList.clear(home: 1, dir: listDir)
        check(!FileManager.default.fileExists(atPath: SshKeyList.url(listDir).path), "with no key left the list is gone")
        _ = asks.take()
        _ = wire.take()
        _ = phoneAsks.take()

        // Declined: the tool fails, nothing is signed.
        declining.on = true
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("msg.sig"))
        let refused = try run("/usr/bin/ssh-keygen", ["-Y", "sign", "-f", "co.pub", "-n", "git", "msg"], dir: dir, socket: socket)
        check(refused.status != 0 && !FileManager.default.fileExists(atPath: dir.appendingPathComponent("msg.sig").path),
              "a declined ask fails the tool and signs nothing")
        declining.on = false
        _ = asks.take()

        // What the agent refuses before anyone is asked.
        func string(_ d: Data) -> Data { withUnsafeBytes(of: UInt32(d.count).bigEndian) { Data($0) } + d }
        func signBody(_ key: Data, _ data: Data) -> Data { Data([13]) + string(key) + string(data) + Data([0, 0, 0, 0]) }
        let failure = sshAgentFailure()
        let notSsh = await agent.reply(to: signBody(coSigned.blob, Data("pay mallory".utf8)), program: "test")
        let unlisted = await agent.reply(to: signBody(try shares[0].sshNewKey().publicKey, Data("x".utf8)), program: "test")
        let unknown = await agent.reply(to: Data([17]), program: "test")
        check(notSsh == failure && unlisted == failure && unknown == failure && asks.take().isEmpty,
              "bytes that are no SSH request, an unlisted key and other requests are refused without an ask")

        try await login(dir: dir, socket: socket, keys: [("own", ownLine), ("co", coLine)], asks: asks)
    }

    /// Every message that crossed between the two devices.
    private final class Wired: @unchecked Sendable {
        private let lock = NSLock()
        private var all: [JSON] = []
        func add(_ m: JSON) { lock.withLock { all.append(m) } }
        func take() -> [JSON] { lock.withLock { defer { all = [] }; return all } }
    }

    /// The co-signing device's sheet: what it was asked, and what it taps.
    private final class PhoneAsks: @unchecked Sendable {
        private let lock = NSLock()
        private var all: [SshAsks.Incoming] = []
        private var tap = SshAsks.Answer.once
        var choice: SshAsks.Answer {
            get { lock.withLock { tap } }
            set { lock.withLock { tap = newValue } }
        }
        func add(_ a: SshAsks.Incoming) { lock.withLock { all.append(a) } }
        func take() -> [SshAsks.Incoming] { lock.withLock { defer { all = [] }; return all } }
    }

    private final class Declining: @unchecked Sendable {
        private let lock = NSLock()
        private var value = false
        var on: Bool {
            get { lock.withLock { value } }
            set { lock.withLock { value = newValue } }
        }
    }

    /// A real sign-in: an sshd of this account on a local port, with only
    /// the key under test authorized. Skipped, saying so, where sshd will
    /// not start as this account.
    private static func login(dir: URL, socket: String, keys: [(String, String)], asks: Asks) async throws {
        let hostKey = dir.appendingPathComponent("hostkey")
        let made = try run("/usr/bin/ssh-keygen", ["-q", "-t", "ed25519", "-N", "", "-f", hostKey.path], dir: dir, socket: nil)
        guard made.status == 0 else { print("skip  a sign-in to sshd: no host key (\(made.err))"); return }
        let port = 20000 + Int.random(in: 0..<20000)
        let user = NSUserName()
        for (name, line) in keys {
            let authorized = dir.appendingPathComponent("\(name).authorized")
            try Data((line + "\n").utf8).write(to: authorized)
            try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: authorized.path)
            let config = """
            Port \(port)
            ListenAddress 127.0.0.1
            HostKey \(hostKey.path)
            AuthorizedKeysFile \(authorized.path)
            PidFile none
            StrictModes no
            UsePAM no
            PasswordAuthentication no
            KbdInteractiveAuthentication no
            LogLevel ERROR
            """
            let cfg = dir.appendingPathComponent("sshd_config")
            try Data((config + "\n").utf8).write(to: cfg)
            let sshd = Process()
            sshd.executableURL = URL(fileURLWithPath: "/usr/sbin/sshd")
            sshd.arguments = ["-D", "-e", "-f", cfg.path]
            sshd.standardError = Pipe()
            sshd.standardOutput = Pipe()
            do { try sshd.run() } catch { print("skip  a sign-in to sshd: \(error.localizedDescription)"); return }
            defer { sshd.terminate() }
            try await Task.sleep(nanoseconds: 700_000_000)
            guard sshd.isRunning else { print("skip  a sign-in to sshd: it will not start as this account"); return }
            let r = try run("/usr/bin/ssh", [
                "-p", "\(port)", "-o", "IdentityAgent=\(socket)", "-o", "IdentitiesOnly=no", "-o", "BatchMode=yes",
                "-o", "StrictHostKeyChecking=no", "-o", "UserKnownHostsFile=/dev/null", "-o", "PreferredAuthentications=publickey",
                "-o", "LogLevel=ERROR", "-F", "/dev/null", "\(user)@127.0.0.1", "echo signed-in",
            ], dir: dir, socket: socket)
            check(r.status == 0 && r.out.contains("signed-in"), "ssh signs in to a real sshd with the \(name) key: \(r.err)")
            let asked = asks.take().filter { if case .login = $0.request { return true } else { return false } }
            if case .login(let asUser, let host)? = asked.last?.request {
                check(asUser == user && host != nil,
                      "the ask names the account and carries the server's key: \(asked.last?.what ?? "")")
            } else {
                check(false, "the sign-in asked once for the \(name) key")
            }
        }
    }
}
