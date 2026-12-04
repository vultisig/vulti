// Upgrade to post-quantum in the model: the one-shot migration of the
// owner's vault (Shared/Core/MigrateV3.swift). Removed with it.
import Foundation

extension AppModel {
    /// Settings, Upgrade to post-quantum: locks (an open session would save
    /// the old vault over the new one), then this device hosts and the two
    /// others scan in turn. Ends locked, on the new vault.
    func migrateToV3() {
        guard let identity, let device, let opened = stored, MigrateV3.can(opened) else { return }
        let unlocked = device.session.unlocked
        let store = self.store
        let deviceName = platform.deviceName
        let auth = self.auth
        lock()
        let id = begin()
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            do {
                let g = try await auth.authenticate(reason: "Upgrade the vault")
                g.invalidate()
                // As the lock saved it.
                guard let stored = try store.load(opened.slot, name: opened.name) else {
                    throw StorageError(message: "The vault is gone")
                }
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                _ = try await MigrateV3.host(
                    server: server, identity: identity, stored: stored, unlocked: unlocked, store: store,
                    name: deviceName,
                    showQR: { step, qr in
                        let title = step == 1 ? "Scan with your other device" : "Now scan with your third device"
                        Task { @MainActor in self.show(.showQR(title: title, qr: qr), id) }
                    },
                    working: {
                        Task { @MainActor in
                            self.show(.working(title: "Upgrading the vault", hint: "Keep all three devices open", done: false), id)
                        }
                    })
                guard id == self.flow else { return }
                self.stopFlow()
                self.hasMain = store.hasMain
                self.screen = .finished(title: "Vault upgraded",
                                        hint: "It is post-quantum now, on all three devices. Unlock it as before, then export a new emergency key")
            } catch {
                self.fail(error, id)
            }
        }
    }
}
