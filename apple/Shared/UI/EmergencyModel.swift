// The emergency key in the model (docs/APP-UI.md "Export emergency key",
// "Opening with the emergency key"). The engines are in
// Shared/Core/EmergencyKey.swift.
import CoreGraphics
import CoreImage
import Foundation

/// The emergency key's picture on screen: the key, and one drawing of it.
struct KeyPicture {
    let key: EmergencyPicture
    let image: CGImage
    /// The PNG that Save image hands on (no metadata).
    let png: Data

    /// A new drawing of `key`: style, palette and decoration picked anew.
    static func draw(_ key: EmergencyPicture) async -> KeyPicture? {
        await Task.detached(priority: .userInitiated) {
            let size = Int(emergencyPictureSize())
            let rgba = key.render(size: UInt32(size))
            guard let image = PictureCodec.image(rgba: rgba, width: size, height: size),
                  let png = PictureCodec.png(image) else { return nil }
            return KeyPicture(key: key, image: image, png: png)
        }.value
    }
}

extension AppModel {
    /// Settings, Export emergency key: the other two devices scan in turn,
    /// then all three reshare. This device locks first: its open vault
    /// would otherwise save the old key share over the new one. Ends on the
    /// key's QR. The decoy vault takes the same steps to a key of the same
    /// look that opens nothing.
    func exportEmergencyKey(_ form: EmergencyForm) {
        guard let identity, let stored, device != nil else { return }
        if case .qr(let passphrase) = form, EmergencyKeys.problem(passphrase, name: stored.name) != nil { return }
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
                let made = try await EmergencyHost.run(
                    server: server, identity: identity, stored: stored, store: store,
                    form: form, name: deviceName,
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
                switch made {
                case .qr(let text):
                    self.stopFlow()
                    self.screen = .emergencyKey(qr: text)
                case .picture(let key):
                    guard let picture = await KeyPicture.draw(key) else { throw EmergencyError.noKeyInPicture }
                    guard id == self.flow else { return }
                    self.stopFlow()
                    self.keyPicture = picture
                    self.screen = .emergencyPicture
                }
            } catch {
                self.fail(error, id)
            }
        }
    }

    /// The emergency key's picture: Another draws the same key anew.
    func redrawKeyPicture() {
        guard screen == .emergencyPicture, let current = keyPicture else { return }
        let id = flow
        Task {
            guard let next = await KeyPicture.draw(current.key), id == self.flow, self.screen == .emergencyPicture else { return }
            self.keyPicture = next
        }
    }

    /// Choose image, or an image dropped on Scan: a Vulti QR in it (a
    /// screenshot of another device's code, a saved QR key) goes on as if
    /// the camera had read it; otherwise it is read as a picture key.
    func scanImage(_ data: Data) {
        guard device == nil || screen == .scanning else { return }
        if let text = Self.qrText(in: data) {
            screen = .scanning
            scanned(text)
        } else {
            choosePicture(data)
        }
    }

    nonisolated static func qrText(in data: Data) -> String? {
        guard let image = CIImage(data: data),
              let detector = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])
        else { return nil }
        return detector.features(in: image).compactMap { ($0 as? CIQRCodeFeature)?.messageString }.first
    }

    /// Choose image on the locked home: the picture is read here, before
    /// anything else; then only the vault name is asked.
    func choosePicture(_ data: Data) {
        guard device == nil else { return }
        let id = begin()
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            do {
                let key = try await Task.detached(priority: .userInitiated) { try EmergencyKeys.open(picture: data) }.value
                guard id == self.flow else { return }
                self.pictureKey = key
                self.screen = .emergencyOpen(text: nil)
            } catch {
                self.fail(error, id)
            }
        }
    }

    /// Open: the passphrase opens the key (no device key yet), or the key
    /// comes from a chosen picture (`text` nil); then one user check finds
    /// the vault for the name, and the key and this device's share unlock
    /// it here, with no link. A wrong name opens the decoy vault, as
    /// anywhere.
    @discardableResult func openWithEmergencyKey(_ text: String?, passphrase: String, name typed: String) -> Bool {
        guard device == nil, let name = try? normalizeVaultName(name: typed) else { return false }
        let fromPicture = pictureKey
        guard text != nil || fromPicture != nil else { return false }
        let id = begin()
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            var grant: AuthGrant?
            do {
                let key: EmergencyKey
                if let text {
                    key = try await Task.detached { try EmergencyKeys.open(text, passphrase: passphrase) }.value
                } else {
                    key = fromPicture!
                }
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
