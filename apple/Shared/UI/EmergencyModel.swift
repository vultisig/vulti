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

/// One-device setup (docs/APP-UI.md "Adding a vault"): the QR key, then
/// the picture key, then a check of each, in this order.
enum OneKeyStep: Equatable {
    case qr, picture, checkQR, checkPicture
}

extension AppModel {
    /// Settings, Export emergency key: the vault's other devices scan in
    /// turn (two, or one in a two-device vault), then they all reshare. This device locks first: its open vault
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
                let made = try await EmergencyHost.export(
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
                guard try await self.showKey(made.key, id) else { return }
                // A two-device vault: the key screens end with the check.
                if let check = made.check {
                    self.keyCheck = check
                    self.checkStored = stored
                }
            } catch {
                self.fail(error, id)
            }
        }
    }

    /// The key an export just made, on its screen: its QR, or its picture.
    /// On the host and on every device that took part. False if the flow
    /// was left while the picture was drawn.
    func showKey(_ key: EmergencyExport, _ id: Int) async throws -> Bool {
        switch key {
        case .qr(let text):
            stopFlow()
            shownKeyQR = text
            screen = .emergencyKey(qr: text)
        case .picture(let key):
            guard let picture = await KeyPicture.draw(key) else { throw EmergencyError.noKeyInPicture }
            guard id == flow else { return false }
            stopFlow()
            keyPicture = picture
            screen = .emergencyPicture
        }
        return true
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
    /// the camera had read it; otherwise it is read as a picture key. On the
    /// check of a two-device key, it is the key read back.
    func scanImage(_ data: Data) {
        if checkingKey { checkImage(data); return }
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
        // A two-device vault has its two devices again after this; a
        // one-device vault has two now.
        let two = stored.isTwoDevice
        let one = stored.isOneDevice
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
                                        hint: one ? "Your vault is on two devices now, and your keys no longer open it. Export an emergency key with both of them"
                                            : two ? "Your vault has two devices again. Export a new emergency key with both of them"
                                                  : "Add your third device the same way, then export a new emergency key")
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

    // MARK: two-device vaults: the key screens and the check

    /// On a check screen (the choice, a QR's passphrase, or the camera).
    var checkingKey: Bool {
        switch screen {
        case .checkKey, .checkScan: return true
        default: return false
        }
    }

    /// Save your emergency key, Make key: the setup's key share (id 4) as a
    /// picture or a QR under the passphrase, then the key screen, which ends
    /// with Check key. Nothing is saved; the share stays in memory.
    func makeSetupKey(_ form: EmergencyForm) {
        if oneStep != nil { makeOneQRKey(form); return }
        // Open after setup on the host; still locked on the guest.
        guard let key = setupKey, let stored = checkStored ?? stored, screen == .emergencyForm(setup: true) else { return }
        let check = EmergencyCheck(share: stored.share, decoyEpoch: 0)
        // One device: share 4 is always the QR key.
        if oneStep != nil, case .picture = form { return }
        switch form {
        case .qr(let passphrase):
            guard let text = try? EmergencyKeys.seal(key, decoyEpoch: 0, passphrase: passphrase, name: stored.name) else { return }
            keyCheck = check
            shownKeyQR = text
            screen = .emergencyKey(qr: text)
        case .picture:
            Task {
                guard let p = try? EmergencyKeys.picture(key, decoyEpoch: 0), let picture = await KeyPicture.draw(p),
                      self.setupKey != nil, self.screen == .emergencyForm(setup: true) else { return }
                self.keyCheck = check
                self.keyPicture = picture
                self.screen = .emergencyPicture
            }
        }
    }

    /// One-device key screens, Make key: share 4 as the QR key under the
    /// passphrase (in the decoy vault, a QR of the same kind holding nothing).
    private func makeOneQRKey(_ form: EmergencyForm) {
        guard oneStep == .qr, screen == .emergencyForm(setup: true), let stored = checkStored ?? stored,
              case .qr(let passphrase) = form,
              let text = try? EmergencyKeys.seal(setupKey, decoyEpoch: oneDecoyEpoch, passphrase: passphrase, name: stored.name)
        else { return }
        keyCheck = oneCheck ?? EmergencyCheck(share: stored.share, decoyEpoch: 0)
        shownKeyQR = text
        screen = .emergencyKey(qr: text)
    }

    /// One-device key screens, Next on the QR key: the picture key (share 5).
    func showPictureKey() {
        guard oneStep == .qr, keyCheck != nil else { return }
        let spare = setupSpare, epoch = oneDecoyEpoch
        Task {
            guard let p = try? EmergencyKeys.picture(spare, decoyEpoch: epoch), let picture = await KeyPicture.draw(p),
                  self.oneStep == .qr else { return }
            self.keyPicture = picture
            self.oneStep = .picture
            self.screen = .emergencyPicture
        }
    }

    /// Check key, on the key screen: Check your emergency key. One device:
    /// the QR key first, then the picture key.
    func startKeyCheck() {
        guard keyCheck != nil else { return }
        checkError = nil
        if let step = oneStep, step == .qr || step == .picture { oneStep = .checkQR }
        screen = .checkKey(text: nil)
    }

    /// The check screen reads back the picture (not the QR) first.
    var checkingPicture: Bool {
        if let oneStep { return oneStep == .checkPicture }
        return keyPicture != nil
    }

    /// Show key again: back to the key as it was shown.
    func showKeyAgain() {
        guard keyCheck != nil else { return }
        checkError = nil
        if keyPicture != nil { screen = .emergencyPicture } else if let q = shownKeyQR { screen = .emergencyKey(qr: q) }
    }

    /// Scan, on the check: the camera, for a printed QR key.
    func scanForCheck() {
        guard keyCheck != nil else { return }
        checkError = nil
        screen = .checkScan
    }

    /// The camera read a code on the check.
    func checkScanned(_ text: String) {
        guard screen == .checkScan else { return }
        takeCheckText(text)
    }

    private func takeCheckText(_ text: String) {
        if isEmergencyKey(text: text) {
            checkError = nil
            screen = .checkKey(text: text)
        } else {
            checkError = "That isn't this vault's key"
            screen = .checkKey(text: nil)
        }
    }

    /// Choose image or a drop, on the check: the QR's image (then its
    /// passphrase) or the picture.
    func checkImage(_ data: Data) {
        guard keyCheck != nil else { return }
        if let text = Self.qrText(in: data) { takeCheckText(text); return }
        checkError = nil
        screen = .checkKey(text: nil)
        Task {
            do {
                let key = try await Task.detached(priority: .userInitiated) { try EmergencyKeys.open(picture: data) }.value
                self.passCheck(key, picture: true)
            } catch {
                if self.checkingKey { self.checkError = FailureText.describe(error) }
            }
        }
    }

    /// The scanned QR key's passphrase, on the check.
    func checkPassphrase(_ text: String, passphrase: String) {
        guard keyCheck != nil, screen == .checkKey(text: text) else { return }
        checkError = nil
        Task {
            do {
                let key = try await Task.detached { try EmergencyKeys.open(text, passphrase: passphrase) }.value
                self.passCheck(key, picture: false)
            } catch {
                if self.checkingKey { self.checkError = FailureText.describe(error) }
            }
        }
    }

    /// The key read back: if it is this vault's, the flag goes and the tick
    /// shows; otherwise the check screen says why.
    private func passCheck(_ key: EmergencyKey, picture: Bool) {
        guard checkingKey, let check = keyCheck else { return }
        do { try check.verify(key) } catch {
            checkError = FailureText.describe(error)
            return
        }
        if let step = oneStep { passOneDeviceCheck(picture: picture, step: step); return }
        if let s = checkStored {
            let store = self.store
            let reload = device == nil
            // Open here (after setup): the open vault's own copy, saved as it is.
            let target = reload ? s : (self.stored ?? s)
            do { try store.setKeyUnchecked(target, false, reload: reload) } catch { Log.net("emergency: flag: \(error)") }
        }
        keyUnsaved = false
        endKeyCheck()
        keyPicture = nil
        screen = .finished(title: "Emergency key checked", hint: "Your vault is ready")
    }

    /// One device: the key read back must be the one asked for (the QR key,
    /// then the picture key). Each clears its own flag; after both, Back up
    /// your vault.
    /// The kind is how the key was read: a picture is the picture key, a QR
    /// (scanned, or its image) the QR key; the decoy's keys too.
    private func passOneDeviceCheck(picture spare: Bool, step: OneKeyStep) {
        guard spare == (step == .checkPicture) else {
            checkError = spare ? "That's your picture key. Check your QR key here."
                               : "That's your QR key. Check your picture key here."
            screen = .checkKey(text: nil)
            return
        }
        checkError = nil
        if !spare {
            oneStep = .checkPicture
            screen = .checkKey(text: nil)
            return
        }
        // Both checked: only now is the vault (or its new share) saved; until
        // then the keys are the only way in.
        endKeyCheck(keepVault: true)
        keyPicture = nil
        if pendingKeys != nil { commitNewKeys() } else { commitAlone() }
    }

    /// Settings, Make new keys (one-device vault; docs/APP-UI.md "Settings"):
    /// this device and the key it was opened with make two new keys, here.
    /// The vault locks first (its open copy would save the old share over
    /// the new one); the new share is saved only once both new keys are
    /// checked. The decoy vault shows keys of the same look and saves nothing.
    func makeNewKeys() {
        guard let stored, let key = emergencyShare, device != nil, stored.isOneDevice else { return }
        let auth = self.auth
        lock()
        let id = begin()
        screen = .working(title: "Making new keys", hint: nil, done: false)
        task = Task {
            do {
                let g = try await auth.authenticate(reason: "Make new keys")
                g.invalidate()
                let made = stored.isDecoy ? nil : try await Task.detached(priority: .userInitiated) {
                    try OneDeviceKeys.reshare(stored, key: key)
                }.value
                guard id == self.flow else { return }
                self.pendingKeys = (stored, made?.share)
                self.setupKey = made?.key
                self.setupSpare = made?.spare
                self.oneDecoyEpoch = made == nil ? stored.share.epoch() + 1 : 0
                self.oneCheck = EmergencyCheck(share: made?.share, decoyEpoch: self.oneDecoyEpoch)
                self.checkStored = stored
                self.oneStep = .qr
                self.screen = .emergencyForm(setup: true)
            } catch {
                self.fail(error, id)
            }
        }
    }

    /// Both new keys are checked: the new share is saved (nothing in the
    /// decoy vault) and the old keys stop working.
    func commitNewKeys() {
        guard let (stored, share) = pendingKeys else { return }
        pendingKeys = nil
        if let share {
            do { try OneDeviceKeys.commit(stored, share: share, store: store) } catch {
                fail(error, flow)
                return
            }
        }
        screen = .finished(title: "New keys checked", hint: "Your old keys no longer open the vault")
    }

    /// One-device setup, Not now (or after saving) on Back up your vault.
    func backupStepDone() {
        guard screen == .keepBackup else { return }
        screen = .secondDevice
    }

    /// Saved on my other device, on Save your emergency key in setup: this
    /// device drops its "key not saved" line, as a passed check does.
    func keySavedElsewhere() {
        guard setupKey != nil else { return }
        if let s = checkStored {
            let reload = device == nil
            let target = reload ? s : (self.stored ?? s)
            do { try store.setKeyUnchecked(target, false, reload: reload) } catch { Log.net("emergency: flag: \(error)") }
        }
        keyUnsaved = false
        endKeyCheck()
        keyPicture = nil
        screen = resting
    }

    /// Not now, on the key screens of a two-device vault: the vault is kept,
    /// and the list says the key is not saved until a check passes.
    func keyNotNow() {
        endKeyCheck()
        keyPicture = nil
        screen = resting
    }

    /// The key screens end: the setup's key share and the check go.
    func endKeyCheck(keepVault: Bool = false) {
        // A one-device vault whose keys were not both checked was never saved.
        if !keepVault, let (_, grant) = pendingAlone { grant.invalidate(); pendingAlone = nil }
        if !keepVault { pendingKeys = nil }
        oneCheck = nil
        oneDecoyEpoch = 0
        setupKey = nil
        setupSpare = nil
        oneStep = nil
        keyCheck = nil
        checkStored = nil
        shownKeyQR = nil
        checkError = nil
    }
}
