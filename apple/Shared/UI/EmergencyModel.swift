// The emergency key in the model (docs/APP-UI.md "Export emergency key",
// "Opening with the emergency key"). The engines are in
// Shared/Core/EmergencyKey.swift.
import Foundation

extension AppModel {
    /// Settings, Export emergency key: the other two devices scan in turn,
    /// then all three reshare. This device locks first: its open vault
    /// would otherwise save the old key share over the new one. Ends on the
    /// key's QR. The decoy vault takes the same steps to a key of the same
    /// look that opens nothing.
    func exportEmergencyKey(_ passphrase: String) {
        guard let identity, let stored, device != nil,
              EmergencyKeys.problem(passphrase, name: stored.name) == nil else { return }
        let store = self.store
        let deviceName = platform.deviceName
        let auth = self.auth
        lock()
        let id = begin()
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            do {
                let g = try await auth.authenticate(reason: "Export emergency key")
                g.invalidate()
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                let text = try await EmergencyHost.run(
                    server: server, identity: identity, stored: stored, store: store,
                    passphrase: passphrase, name: deviceName,
                    showQR: { step, qr in
                        let title = step == 1 ? "Scan with your other device" : "Now scan with your third device"
                        Task { @MainActor in self.show(.showQR(title: title, qr: qr), id) }
                    },
                    working: {
                        Task { @MainActor in
                            self.show(.working(title: "Making the emergency key", hint: nil, done: false), id)
                        }
                    })
                guard id == self.flow else { return }
                self.stopFlow()
                self.screen = .emergencyKey(qr: text)
            } catch {
                self.fail(error, id)
            }
        }
    }

    /// Open: the passphrase opens the key (no device key yet), then one user
    /// check finds the vault for the name, and the key and this device's
    /// share unlock it here, with no link. A wrong name opens the decoy
    /// vault, as anywhere.
    @discardableResult func openWithEmergencyKey(_ text: String, passphrase: String, name typed: String) -> Bool {
        guard device == nil, let name = try? normalizeVaultName(name: typed) else { return false }
        let id = begin()
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            var grant: AuthGrant?
            do {
                let key = try await Task.detached { try EmergencyKeys.open(text, passphrase: passphrase) }.value
                let (g, found) = try await self.open(name, reason: "Open \(name)?")
                grant = g
                guard let stored = found.vault else { throw VaultNameError.missing }
                let (unlocked, share) = try EmergencyKeys.unlock(stored, with: key)
                try await self.enterUnlocked(stored, unlocked, outcome: nil, grant: g, id)
                guard id == self.flow, self.device != nil else { return }
                self.emergencyShare = share
                self.openedWithEmergency = true
            } catch {
                grant?.invalidate()
                self.fail(error, id)
            }
        }
        return true
    }

    /// Add device on a device opened with the emergency key: only the new
    /// device scans. This device locks when it is done; the key is used up.
    func addDeviceWithEmergencyKey() {
        guard let identity, let stored, let emergency = emergencyShare, device != nil else { return }
        let id = begin()
        let store = self.store
        let deviceName = platform.deviceName
        let auth = self.auth
        let decoyVault = contents.decoy?.vault
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            do {
                let g = try await auth.authenticate(reason: "Add a device")
                g.invalidate()
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                _ = try await AddDeviceHost.runWithEmergencyKey(
                    server: server, identity: identity, stored: stored, emergency: emergency, store: store,
                    decoyVault: decoyVault,
                    showQR: { qr in
                        Task { @MainActor in self.show(.showQR(title: "Scan with the new device", qr: qr), id) }
                    },
                    working: {
                        Task { @MainActor in self.show(.working(title: "Adding the new device", hint: nil, done: false), id) }
                    })
                guard id == self.flow else { return }
                self.lock()
                self.screen = .finished(title: "Device added",
                                        hint: "Add your third device the same way, then export a new emergency key")
            } catch {
                if id == self.flow {
                    self.stopFlow()
                    self.screen = self.resting
                    if !(error is AuthCancelled || error is CancellationError || (error as? ProtocolError) == .cancelled) {
                        self.error = FailureText.describe(error)
                    }
                }
            }
        }
    }
}
