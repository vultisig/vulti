// The Mac's SSH agent (docs/SPEC.md 6.31): serves SshAgentSocket while
// Settings, SSH agent is on. A key in this Mac's Secure Enclave signs after
// one Touch ID that says what is being signed and for which program; the
// vault need not be unlocked, and the window need not be open.
import AppKit
import Foundation
import ServiceManagement

/// Settings, SSH agent: on this Mac only, not in the vault.
enum SshAgentSetting {
    static let key = "sshAgent"

    static var on: Bool { UserDefaults.standard.bool(forKey: key) }

    /// The lines for `~/.ssh/config`. Vulti does not edit that file.
    static var configLines: String {
        "Host *\n  IdentityAgent \"\(SshAgentSocket.defaultPath())\""
    }

    /// With the agent on, Vulti opens at login; off, it no longer does.
    static func openAtLogin(_ on: Bool) {
        do {
            if on {
                if SMAppService.mainApp.status != .enabled { try SMAppService.mainApp.register() }
            } else if SMAppService.mainApp.status == .enabled {
                try SMAppService.mainApp.unregister()
            }
        } catch {
            Log.net("ssh agent: open at login: \(error.localizedDescription)")
        }
    }
}

@MainActor
final class SshAgentService {
    private let homes: Homes
    private var socket: SshAgentSocket?

    /// The device's homes: the key list is one for them all, each key says
    /// which home's vault it is in, and the agent offers the active one's.
    init(homes: Homes) {
        self.homes = homes
    }

    var running: Bool { socket != nil }

    func start() {
        guard socket == nil else { return }
        let homes = homes
        let dir = homes.dir
        let secrets = homes.secrets
        let name = MacPlatform.macName
        let root = homes.sharedDir
        // The active vault's keys only, as it is at each request.
        let agent = SshAgent(keys: { let front = homes.front; return SshKeyList.load(dir, active: front.number, mark: front.mark) }) { ask, data in
            // This Mac's id in the vault the key is in.
            let me = homes.home(ask.key.homeNumber)?.main.mainRoster()?.device ?? 0
            return await Self.sign(ask, data, secrets: secrets, me: me, name: name, root: root)
        }
        let s = SshAgentSocket(path: SshAgentSocket.defaultPath(), agent: agent)
        do {
            try s.start()
            socket = s
        } catch {
            Log.net("ssh agent: \(error.localizedDescription)")
        }
    }

    func stop() {
        socket?.stop()
        socket = nil
    }

    /// One user check per signature, naming the key, the use and the program.
    private static func sign(_ ask: SshAsk, _ data: Data, secrets: SecretStore, me: UInt8, name: String, root: URL) async -> Data? {
        if ask.key.isCoSigned {
            // Touch ID here, then another device's answer (SshAsks).
            return await SshAsks.shared.sign(ask, data, me: me, name: name)
        }
        guard let key = SshDeviceKeys.load(secrets, blob: ask.key.blob) else {
            Log.net("ssh agent: this Mac no longer has that key")
            return nil
        }
        // Shown as "Vulti is trying to <reason>."
        let reason = ask.reason(for: say(ask.program))
        do {
            // (Counted as a check that holds the home in front: `AppModel.frontBusy`.)
            let grant = try await FrontHoldingAuthenticator(inner: DeviceOwnerAuthenticator(), root: root).authenticate(reason: reason)
            return try sshDeviceSignature(der: try key.sign(data, grant: grant))
        } catch {
            Log.net("ssh agent: not signed (\(ask.what))")
            return nil
        }
    }
}
