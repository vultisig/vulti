// Vulti's SSH agent (docs/SPEC.md 6.31): ssh and git ask it for keys and
// signatures over a socket, as they ask ssh-agent.
//
// Two kinds of key. A device key ("This Mac") is a P-256 key in the Secure
// Enclave, served as ecdsa-sha2-nistp256: one user check per signature, no
// other device, and gone with the Mac. A co-signed key ("Two devices") is
// an Ed25519 key no device holds: this device and one other sign together.
//
// The agent lists public keys with no prompt, from a file beside the quick
// store that an unlock rewrites (SshKeyList): a public key is not a secret,
// and ssh asks for the list on every connection. It signs only what the
// core says is an SSH sign-in with that key or an SSH signature
// (sshDescribe), after the user has seen what it is.
import CryptoKit
import Foundation
import LocalAuthentication
import Security

/// A key the agent offers.
struct SshListedKey: Codable, Sendable, Equatable {
    /// Its public key blob.
    var blob: Data
    /// What the user calls it; the comment ssh shows.
    var name: String
    /// "device:<id>" (a key in that device's hardware) or "two".
    var signer: String
    /// A co-signed key's id.
    var keyId: Data?
    /// The home whose vault it is in (docs/APP-PROTOCOL.md "Homes": the
    /// list is kept once, for every home). nil: a list from before homes,
    /// read as home 0.
    var home: Int?
    var homeNumber: Int { home ?? 0 }
    /// The mark of the vault it is in. A home's number can come to hold
    /// another vault (Delete vault, then (+)): a key is that vault's only
    /// while the home under its number holds the vault with this mark.
    /// nil: a list from before marks, read as its home's vault.
    var mark: String?
    /// The key is of the vault with `mark` (the vault its home holds now).
    func isOf(_ vault: String?) -> Bool { vault != nil && (mark == nil || mark == vault) }

    var isCoSigned: Bool { signer == sshSignerTwo() }

    /// The signer of a key in the hardware of the device `id`.
    static func deviceSigner(_ id: UInt8) -> String { "device:\(id)" }
}

/// The agent's list: the public keys of the main vault's SSH keys that
/// Vulti signs with, in `ssh-keys.json`. Never a private key or a handle.
enum SshKeyList {
    static func url(_ dir: URL) -> URL { dir.appendingPathComponent("ssh-keys.json") }

    static func load(_ dir: URL) -> [SshListedKey] {
        guard let data = try? Data(contentsOf: url(dir)) else { return [] }
        return (try? JSONDecoder().decode([SshListedKey].self, from: data)) ?? []
    }

    /// What the agent on this device offers and signs with: the active
    /// vault's keys only (docs/APP-PROTOCOL.md "Homes", "Outside the app"),
    /// `home` being the home in front. The other vault's stay in the list
    /// for the asks its own devices send, and are never offered here.
    /// `mark`: the mark of the vault that home holds now. A key listed
    /// for another vault that had that number is not offered.
    static func load(_ dir: URL, active home: Int, mark: String?) -> [SshListedKey] {
        load(dir).filter { $0.homeNumber == home && $0.isOf(mark) }
    }

    /// The keys of home `home`, whose vault has `mark`, are now `keys`; the other home's stay.
    static func save(_ keys: [SshListedKey], home: Int, mark: String?, dir: URL) {
        let mine = keys.map { k -> SshListedKey in var k = k; k.home = home; k.mark = mark; return k }
        save(load(dir).filter { $0.homeNumber != home } + mine, dir: dir)
    }

    /// At a start: the keys of a vault that is no longer here leave the
    /// list (a Delete vault cut short before `clear`). `marks`: each
    /// home's vault's mark, by number; a home with no vault has none.
    /// `none`: the homes known to hold no vault. Only a key that says its
    /// vault goes, and only when its home holds none or holds a vault whose
    /// mark was read and is another: a key from before marks, and a home
    /// whose mark could not be read, lose nothing.
    static func prune(_ dir: URL, marks: [Int: String], none: Set<Int>) {
        let all = load(dir)
        let left = all.filter { k in
            guard let own = k.mark else { return true }
            if none.contains(k.homeNumber) { return false }
            return marks[k.homeNumber].map { $0 == own } ?? true
        }
        guard left.count != all.count else { return }
        if left.isEmpty { clear(dir) } else { save(left, dir: dir) }
    }

    /// Home `home` has no main vault any more: its keys leave the list.
    /// (The other home keeps its number: a home's folder is never renamed.)
    static func clear(home: Int, dir: URL) {
        let left = load(dir).filter { $0.homeNumber != home }
        if left.isEmpty { clear(dir) } else { save(left, dir: dir) }
    }

    static func save(_ keys: [SshListedKey], dir: URL) {
        guard let data = try? JSONEncoder().encode(keys) else { return }
        try? data.write(to: url(dir), options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        try? FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: url(dir).path)
    }

    /// This device has no main vault any more.
    static func clear(_ dir: URL) {
        try? FileManager.default.removeItem(at: url(dir))
    }

    /// The keys among `entries` that Vulti signs with on the device `me`:
    /// co-signed keys, and keys in this device's own hardware. A pasted key
    /// has no signer and is left out; so is another device's key.
    static func keys(in entries: [Entry], me: UInt8) -> [SshListedKey] {
        entries.compactMap { e in
            guard !e.deleted, let item = e.item, item.kind == "ssh",
                  let signer = item.fields[sshSignerField()],
                  signer == sshSignerTwo() || signer == SshListedKey.deviceSigner(me),
                  let line = item.fields["public_key"],
                  let blob = try? sshKeyBlob(line: line) else { return nil }
            let keyId = item.fields[sshKeyIdField()].flatMap(Data.init(hex:))
            if signer == sshSignerTwo(), keyId?.count != 16 { return nil }
            return SshListedKey(blob: blob, name: itemTitle(item: item), signer: signer, keyId: keyId)
        }
    }
}

extension Data {
    /// From lower- or upper-case hex; nil if it is not hex.
    init?(hex: String) {
        guard hex.count % 2 == 0 else { return nil }
        var out = Data(capacity: hex.count / 2)
        var i = hex.startIndex
        while i < hex.endIndex {
            let j = hex.index(i, offsetBy: 2)
            guard let b = UInt8(hex[i..<j], radix: 16) else { return nil }
            out.append(b)
            i = j
        }
        self = out
    }

    var hex: String { map { String(format: "%02x", $0) }.joined() }
}

// MARK: - Device keys

/// A signing key that stays in this device.
protocol SshDeviceKey: Sendable {
    var storage: KeyStorage { get }
    /// X9.63. Reading it needs no user check.
    func publicKey() throws -> Data
    /// ECDSA over SHA-256 of `data`, DER, under the user check `grant`.
    func sign(_ data: Data, grant: AuthGrant) throws -> Data
}

/// A Secure Enclave signing key that needs user presence on every use;
/// only its encrypted handle is stored, in the keychain.
struct EnclaveSshKey: SshDeviceKey {
    let handle: Data
    var storage: KeyStorage { .secureEnclave }

    func publicKey() throws -> Data {
        do { return try SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: handle).publicKey.x963Representation } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }

    func sign(_ data: Data, grant: AuthGrant) throws -> Data {
        do {
            let key = try SecureEnclave.P256.Signing.PrivateKey(dataRepresentation: handle,
                                                                authenticationContext: grant.context)
            return try key.signature(for: data).derRepresentation
        } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }
}

/// A software signing key: tests, and the fallback where the Secure Enclave
/// cannot make one. The user check is then the app's alone.
struct SoftwareSshKey: SshDeviceKey {
    let key: P256.Signing.PrivateKey
    init(_ key: P256.Signing.PrivateKey = P256.Signing.PrivateKey()) { self.key = key }
    var storage: KeyStorage { .software }
    func publicKey() throws -> Data { key.publicKey.x963Representation }
    func sign(_ data: Data, grant: AuthGrant) throws -> Data {
        do { return try key.signature(for: data).derRepresentation } catch {
            throw VultiError.DeviceKey(reason: "\(error)")
        }
    }
}

/// This device's SSH keys: each under an account named by its public key,
/// so the agent finds the key for a blob without any list.
enum SshDeviceKeys {
    private static let enclave: UInt8 = 1
    private static let software: UInt8 = 2

    static func account(_ blob: Data) -> String {
        "sshkey." + SHA256.hash(data: blob).prefix(16).map { String(format: "%02x", $0) }.joined()
    }

    /// A new key, stored: its public key blob and the key. In the Secure
    /// Enclave where there is one; `hardware: false` (the harness) makes a
    /// software key, which no user check guards.
    static func create(_ secrets: SecretStore, hardware: Bool = true) throws -> (blob: Data, key: SshDeviceKey) {
        var made: (UInt8, Data, SshDeviceKey)?
        if hardware, SecureEnclave.isAvailable {
            do {
                var error: Unmanaged<CFError>?
                guard let ac = SecAccessControlCreateWithFlags(
                    nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, [.privateKeyUsage, .userPresence], &error) else {
                    throw error!.takeRetainedValue() as Error
                }
                let key = try SecureEnclave.P256.Signing.PrivateKey(accessControl: ac)
                made = (enclave, key.dataRepresentation, EnclaveSshKey(handle: key.dataRepresentation))
            } catch {
                Log.net("ssh key: Secure Enclave unavailable (\(error))")
            }
        }
        if made == nil {
            let key = P256.Signing.PrivateKey()
            made = (software, key.rawRepresentation, SoftwareSshKey(key))
        }
        let (tag, stored, key) = made!
        let blob = try sshDeviceKey(x963: try key.publicKey())
        try secrets.set(account(blob), Data([tag]) + stored)
        return (blob, key)
    }

    static func load(_ secrets: SecretStore, blob: Data) -> SshDeviceKey? {
        guard let stored = secrets.get(account(blob)), let tag = stored.first else { return nil }
        let body = Data(stored.dropFirst())
        switch tag {
        case enclave: return EnclaveSshKey(handle: body)
        case software: return (try? P256.Signing.PrivateKey(rawRepresentation: body)).map { SoftwareSshKey($0) }
        default: return nil
        }
    }

    static func delete(_ secrets: SecretStore, blob: Data) {
        secrets.delete(account(blob))
    }
}

// MARK: - Requests

/// One request to sign: the key, what the bytes are, and who asked.
struct SshAsk: Sendable {
    let key: SshListedKey
    let request: SshRequest
    /// The program on the socket, as "ssh (git)": its name and its parent's.
    let program: String

    /// "sign in as git" / "sign a git commit".
    var what: String {
        switch request {
        case .login(let user, _): return "sign in as \(user)"
        case .signature(let namespace):
            switch namespace {
            case "git": return "sign a git commit"
            case "file": return "sign a file"
            default: return "sign (\(namespace))"
            }
        }
    }

    /// `what` as a title, in the device's language: "Sign in as git", "Sign a git commit".
    var whatLine: String {
        switch request {
        case .login(let user, _): tr("Sign in as {0}", user)
        case .signature("git"): tr("Sign a git commit")
        case .signature("file"): tr("Sign a file")
        case .signature(let namespace): tr("Sign ({0})", namespace)
        }
    }

    /// The user check's reason, for `who` (a program or a device). Shown as "Vulti is trying to <reason>."
    func reason(for who: String) -> String {
        switch request {
        case .login(let user, _): tr("sign in as {0} with the SSH key “{1}”, for {2}", user, key.name, who)
        case .signature("git"): tr("sign a git commit with the SSH key “{0}”, for {1}", key.name, who)
        case .signature("file"): tr("sign a file with the SSH key “{0}”, for {1}", key.name, who)
        case .signature(let namespace): tr("sign ({0}) with the SSH key “{1}”, for {2}", namespace, key.name, who)
        }
    }
}

/// The agent, without its socket: one request body in, one frame out.
struct SshAgent: Sendable {
    /// The keys it offers now.
    let keys: @Sendable () -> [SshListedKey]
    /// The SSH signature blob of the bytes for an ask the core accepted,
    /// or nil: declined, cancelled, no second device.
    let sign: @Sendable (SshAsk, Data) async -> Data?

    func reply(to body: Data, program: String) async -> Data {
        switch sshAgentRequest(body: body) {
        case .identities:
            return sshAgentIdentities(keys: keys().map { SshIdentity(blob: $0.blob, comment: $0.name) })
        case .sign(let blob, let data):
            guard let key = keys().first(where: { $0.blob == blob }),
                  let request = try? sshDescribe(data: data, key: blob) else {
                Log.net("ssh agent: refused a request to sign (\(program))")
                return sshAgentFailure()
            }
            guard let signature = await sign(SshAsk(key: key, request: request, program: program), data) else {
                return sshAgentFailure()
            }
            return sshAgentSignature(signature: signature)
        case .other:
            return sshAgentFailure()
        }
    }
}

#if os(macOS)
/// The agent's socket: `SSH_AUTH_SOCK`, or `IdentityAgent` in ssh's config.
/// Any program of this account may connect, as with ssh-agent; another
/// account's may not. One thread per connection.
final class SshAgentSocket: @unchecked Sendable {
    let path: String
    private let agent: SshAgent
    private let queue = DispatchQueue(label: "vulti.ssh-agent")
    private var fd: Int32 = -1
    private var source: DispatchSourceRead?

    init(path: String, agent: SshAgent) {
        self.path = path
        self.agent = agent
    }

    static func defaultPath() -> String {
        VaultStore.appSupport().appendingPathComponent("ssh-agent.sock").path
    }

    func start() throws {
        let s = try UnixSocket.listen(path)
        fd = s
        let src = DispatchSource.makeReadSource(fileDescriptor: s, queue: queue)
        src.setEventHandler { [weak self] in self?.acceptOne() }
        src.setCancelHandler { close(s) }
        source = src
        src.resume()
        Log.net("ssh agent: listening")
    }

    func stop() {
        source?.cancel()
        source = nil
        fd = -1
        unlink(path)
    }

    private func acceptOne() {
        let c = accept(fd, nil, nil)
        guard c >= 0 else { return }
        var one: Int32 = 1
        setsockopt(c, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        var uid = uid_t.max, gid = gid_t.max
        guard getpeereid(c, &uid, &gid) == 0, uid == getuid() else { close(c); return }
        let program = Self.program(c)
        let agent = self.agent
        Thread.detachNewThread {
            defer { close(c) }
            while let header = NativeFrame.readExact(c, 4),
                  let n = sshAgentBodyLength(header: header),
                  let body = NativeFrame.readExact(c, Int(n)) {
                let sem = DispatchSemaphore(value: 0)
                let box = FrameBox()
                Task.detached {
                    box.value = await agent.reply(to: body, program: program)
                    sem.signal()
                }
                sem.wait()
                guard NativeFrame.writeAll(c, box.value) else { return }
            }
        }
    }

    /// Sent to the co-signing device, so kept in English; shown through `say`.
    static let someProgram = shown("a program")

    /// "ssh (git)": the program on the socket and the one that started it.
    /// For the prompt only: a program picks its own name.
    static func program(_ fd: Int32) -> String {
        var pid: pid_t = 0
        var len = socklen_t(MemoryLayout<pid_t>.size)
        guard getsockopt(fd, SOL_LOCAL, LOCAL_PEERPID, &pid, &len) == 0, pid > 0 else { return someProgram }
        func name(_ pid: pid_t) -> (String, pid_t)? {
            var info = proc_bsdinfo()
            let size = Int32(MemoryLayout<proc_bsdinfo>.size)
            guard proc_pidinfo(pid, PROC_PIDTBSDINFO, 0, &info, size) == size else { return nil }
            let text = withUnsafeBytes(of: &info.pbi_name) { raw in
                String(decoding: raw.prefix { $0 != 0 }, as: UTF8.self)
            }
            return (text.isEmpty ? someProgram : text, pid_t(info.pbi_ppid))
        }
        guard let (own, parent) = name(pid) else { return someProgram }
        guard parent > 1, let (by, _) = name(parent), by != own else { return own }
        return "\(own) (\(by))"
    }
}

private final class FrameBox: @unchecked Sendable {
    var value = Data()
}

/// A listening Unix socket at `path`, readable by this account only.
enum UnixSocket {
    static func listen(_ path: String) throws -> Int32 {
        let dir = (path as NSString).deletingLastPathComponent
        if !dir.isEmpty {
            try FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true,
                                                    attributes: [.posixPermissions: 0o700])
        }
        unlink(path)
        let s = socket(AF_UNIX, SOCK_STREAM, 0)
        guard s >= 0 else { throw StorageError(message: "socket: \(errno)") }
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        let bytes = Array(path.utf8)
        guard bytes.count < MemoryLayout.size(ofValue: addr.sun_path) else {
            close(s)
            throw StorageError(message: "socket path too long")
        }
        withUnsafeMutableBytes(of: &addr.sun_path) { raw in
            raw.copyBytes(from: bytes)
            raw[bytes.count] = 0
        }
        let size = socklen_t(MemoryLayout<sockaddr_un>.size)
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(s, $0, size) }
        }
        guard bound == 0 else { close(s); throw StorageError(message: "bind: \(errno)") }
        chmod(path, 0o600)
        guard Darwin.listen(s, 8) == 0 else { close(s); throw StorageError(message: "listen: \(errno)") }
        return s
    }
}
#endif
