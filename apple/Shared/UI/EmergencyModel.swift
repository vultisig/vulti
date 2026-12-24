// The emergency key in the model (docs/APP-UI.md "Export emergency key",
// "Opening with the emergency key"). The engines are in
// Shared/Core/EmergencyKey.swift.
import CoreGraphics
import CoreImage
import Foundation

/// The emergency key's picture on screen: the picture the user chose, with
/// the key hidden in it (docs/SPEC.md 6.18, "The hidden picture key").
struct KeyPicture {
    let image: CGImage
    /// The PNG that Save image hands on (no metadata).
    let png: Data

    /// `key` hidden in `rgba`, checked against prints and screenshots.
    /// Seconds; off the main thread. Throws `pictureCantHold` when no
    /// strength survives a print.
    static func hide(_ key: HiddenPicture, rgba: Data, width: Int, height: Int) async throws -> KeyPicture {
        try await Task.detached(priority: .userInitiated) {
            let m: MarkedPicture
            do { m = try key.hide(rgba: rgba, width: UInt32(width), height: UInt32(height)) } catch VultiError.Other {
                throw EmergencyError.pictureCantHold
            }
            guard let image = PictureCodec.image(rgba: m.rgba, width: Int(m.width), height: Int(m.height)),
                  let png = PictureCodec.png(image) else { throw EmergencyError.pictureCantHold }
            return KeyPicture(image: image, png: png)
        }.value
    }
}

/// The gallery of pictures to hide a key in (docs/APP-UI.md): fixed, the
/// same on every device.
enum KeyGallery {
    static var count: Int { Int(emergencyGalleryCount()) }
    /// The long side the chosen picture is made at; `hide` keeps it.
    static let side = 2048

    static func thumbnail(_ index: Int, side: Int) -> CGImage? {
        PictureCodec.image(rgba: emergencyGalleryPicture(index: UInt32(index), width: UInt32(side), height: UInt32(side)),
                           width: side, height: side)
    }

    static func style(_ index: Int) -> String { emergencyGalleryStyle(index: UInt32(index)) }
}

/// One-device setup (docs/APP-UI.md "Adding a vault"): the QR code, then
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
    /// `removing`: a co-signer that the key change leaves out, then gone.
    func exportEmergencyKey(_ form: EmergencyForm, removing: UInt8? = nil) {
        guard let identity, let stored, device != nil else { return }
        if case .qr(let passphrase) = form, EmergencyKeys.problem(passphrase, name: stored.name) != nil { return }
        let store = self.store
        let deviceName = platform.deviceName
        let auth = self.auth
        // The other devices open their scanners (`scan_ask`): sent before the lock, which
        // closes this device's links.
        let ask = CodePieces.shared.askScan(for: "export", by: deviceName, mark: home.mark)
        lock()
        let id = begin()
        scanAskOut = ask
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            do {
                let g = try await auth.authenticate(reason: tr("Export emergency key"))
                g.invalidate()
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                let made = try await EmergencyHost.export(
                    server: server, identity: identity, stored: stored, store: store,
                    form: form, name: deviceName,
                    showQR: { step, qr in
                        let title = step == 1 ? tr("Scan with your other device") : tr("Now scan with your third device")
                        Task { @MainActor in self.show(.showQR(title: title, qr: qr), id) }
                    },
                    working: {
                        Task { @MainActor in
                            // Every device has scanned.
                            if id == self.flow { self.endScanAsk() }
                            self.show(.working(title: tr("Making the emergency key"), hint: nil, done: false), id)
                        }
                    },
                    joined: self.joinHook(id))
                if let removing { self.cosignerRemoved(removing, decoy: stored.isDecoy) }
                guard id == self.flow else { made.link?.end(); return }
                // Opened again here at the end (docs/APP-PROTOCOL.md "Ending unlocked"): the list
                // behind the key screens, whose Done goes to it.
                if let opened = made.opened {
                    do { try await self.enterUnlocked(opened.stored, opened.unlocked, outcome: nil, grant: nil, id) }
                    catch { Log.net("export: reopen: \(error)") }
                }
                guard id == self.flow, try await self.showKey(made.key, id) else {
                    made.link?.end()
                    return
                }
                // A device that did not confirm: the key as usual, and a line.
                self.keyNotConfirmed = made.notConfirmedLine
                // A two-device vault: the key screens end with the check.
                if let check = made.check {
                    self.keyCheck = check
                    self.checkStored = made.opened?.stored ?? stored
                }
                // A picture key: every device that took part offers it.
                self.attachPictureLink(made.link)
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
            guard id == flow else { return false }
            stopFlow()
            showPictureChoice(key)
        }
        return true
    }

    /// The picture key's screen, first choosing the picture: Upload, or one
    /// from the gallery.
    func showPictureChoice(_ key: HiddenPicture) {
        pictureToHide = key
        keyPicture = nil
        pictureError = nil
        hidingPicture = false
        screen = .emergencyPicture
    }

    /// The picture key's live link (`PictureKeyLink`): its events reach the
    /// screens here, in order, while it is the current one.
    func attachPictureLink(_ link: PictureKeyLink?, checkIfMade: EmergencyCheck? = nil) {
        guard let link else { return }
        pictureLink?.end()
        pictureLink = link
        checkIfMadeHere = checkIfMade
        link.attach { [weak self] e in
            DispatchQueue.main.async { MainActor.assumeIsolated { self?.pictureEvent(e, from: link) } }
        }
    }

    /// `picture_made`, `key_checked` or a closed connection, from the link.
    func pictureEvent(_ e: PictureKeyLink.Event, from link: PictureKeyLink) {
        guard link === pictureLink else { return }
        switch e {
        case .made(let by, let dropped):
            // One that made a picture already, or is hiding one, keeps it.
            guard dropped else { return }
            setupPicture = nil
            // The picture follows (`picture`), while the connection is open.
            receivingPicture = !link.closed && link.received == nil
            // It leaves the picture choice (in setup, the form choice).
            let onChoice = (screen == .emergencyPicture && keyPicture == nil) || screen == .emergencyForm(setup: true)
            guard onChoice else { return }
            if screen == .emergencyForm(setup: true), keyCheck == nil, let s = checkStored ?? stored {
                keyCheck = EmergencyCheck(share: s.share, decoyEpoch: 0)
            }
            pictureToHide = nil
            pictureError = nil
            hidingPicture = false
            pictureMadeOn = by
            screen = .pictureMadeOn(by)
        case .picture:
            // The picture made there, whole and checked against K: this
            // device's key screen shows it (a later one replaces it). In
            // setup before the form choice, Make key picks it up.
            guard pictureMadeOn != nil else { return }
            showReceivedPicture(from: link)
        case .pictureDropped:
            // Picture key made on <by>, with no picture, unless one came.
            if keyPicture == nil { receivingPicture = false }
        case .checked(let by):
            // The link cleared the saved flag; the open vault's line goes too.
            if let s = stored { keyUnsaved = s.keyNotChecked || s.spareNotChecked }
            // The key screens are still up (the link ends with them): the tick.
            endKeyCheck()
            keyPicture = nil
            screen = .finished(title: tr("Emergency key checked"), hint: PictureKeyLink.Copy.checkedOn(by))
        case .everywhere:
            // Done or Check key may show now (`keyWaiting`).
            objectWillChange.send()
        case .closed(let made):
            // K is gone. A picture made here stays on screen, without
            // Choose another picture.
            setupPicture = nil
            receivingPicture = false
            objectWillChange.send()
            guard !made else { return }
            guard screen == .emergencyPicture && keyPicture == nil else { return }
            pictureToHide = nil
            pictureError = nil
            hidingPicture = false
            screen = .noPictureHere(hint: PictureKeyLink.Copy.makeItOn(host: link.hostName, setup: link.setup))
        }
    }

    /// The picture another device made and sent, on this device's key
    /// screen: the picture, its warning, Save image, Save to Files, Done or
    /// Check key, "Made on <device>". Held in memory only, like K.
    private func showReceivedPicture(from link: PictureKeyLink) {
        guard let r = link.received else { return }
        receivingPicture = false
        keyPicture = KeyPicture(image: r.image, png: r.png)
        pictureFrom = r.by
        // On the check screens it waits for Show key again.
        if screen == .pictureMadeOn(r.by) || screen == .emergencyPicture { screen = .emergencyPicture }
    }

    /// Choose another picture needs the picture key, which a closed
    /// connection takes away; a picture made on another device has none.
    var canChooseAnotherPicture: Bool { pictureFrom == nil && (pictureLink.map { $0.key != nil } ?? true) }

    /// Choose another picture: the same key, in another picture.
    func chooseAnotherPicture() {
        guard screen == .emergencyPicture, pictureToHide != nil, !hidingPicture, canChooseAnotherPicture else { return }
        keyPicture = nil
        pictureError = nil
    }

    /// A picture of the user's own (Photos, Files, a drop) for the key.
    func hideInUploaded(_ data: Data) {
        guard let px = PictureCodec.rgba(from: data) else {
            pictureError = tr("That file isn't a picture")
            return
        }
        hideIn(rgba: px.rgba, width: px.width, height: px.height)
    }

    /// Gallery picture `index` for the key.
    func hideInGallery(_ index: Int) {
        let side = KeyGallery.side, h = side * 3 / 4
        hideIn(rgba: emergencyGalleryPicture(index: UInt32(index), width: UInt32(side), height: UInt32(h)),
               width: side, height: h)
    }

    private func hideIn(rgba: Data, width: Int, height: Int) {
        guard screen == .emergencyPicture, let key = pictureToHide, keyPicture == nil, !hidingPicture else { return }
        // Live: the link must still hold K (another device may have made the
        // picture, or the connection closed).
        let link = pictureLink
        if let link, link.beginHiding() == nil { return }
        hidingPicture = true
        pictureError = nil
        let id = flow
        Task {
            do {
                let picture = try await KeyPicture.hide(key, rgba: rgba, width: width, height: height)
                // The first picture made here tells the other devices; each
                // picture made here is sent to them, as Save to Files writes it.
                // Sent as a JPEG, a fifth of the size; the other devices keep a PNG of it.
                let sent = link == nil ? nil : await Task.detached(priority: .userInitiated) { PictureCodec.jpeg(picture.image) }.value
                let counts = link?.endHiding(made: true, png: sent ?? picture.png) ?? true
                guard counts, id == self.flow, self.screen == .emergencyPicture, self.pictureToHide === key else { return }
                self.keyPicture = picture
                // A two-device export's guest: made here, its run ends with the check.
                if self.keyCheck == nil, let check = self.checkIfMadeHere { self.keyCheck = check }
            } catch {
                link?.endHiding(made: false)
                guard id == self.flow, self.pictureToHide === key else { return }
                self.pictureError = FailureText.describe(error)
            }
            if id == self.flow { self.hidingPicture = false }
        }
    }

    /// Choose image, or an image dropped on Scan: a Vulti QR in it (a
    /// screenshot of another device's code, a saved QR code) goes on as if
    /// the camera had read it; otherwise it is read as a picture key. On the
    /// check of a two-device key, it is the key read back.
    func scanImage(_ data: Data) {
        if checkingKey { checkImage(data); return }
        guard device == nil || screen == .scanning || screen == .keyOpen else { return }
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
        let fromPicture = pictureKey, then = afterCode
        afterCode = nil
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
                let (g, found) = try await self.open(name, reason: tr("Open {0}?", name))
                grant = g
                guard let stored = found.vault else {
                    // No vault here at all: a one-device vault's key on a new
                    // device. Offer the restore (docs/APP-UI.md).
                    g.invalidate()
                    guard id == self.flow else { return }
                    self.restoring = RestoreRead(name: name, first: key, firstPicture: text == nil)
                    self.screen = .restoreOffer
                    return
                }
                let (unlocked, share) = try EmergencyKeys.unlock(stored, with: key)
                try await self.enterUnlocked(stored, unlocked, outcome: nil, grant: g, id)
                guard id == self.flow, self.device != nil else { return }
                self.emergencyShare = share
                self.openedWithEmergency = true
                then?(self)
            } catch {
                grant?.invalidate()
                self.fail(error, id)
            }
        }
        return true
    }

    /// Add device on a device opened with the emergency key: only the new
    /// device scans. This device locks when it is done; the key is used up.
    /// `key`: the key just read for Replace device (`replaceWithEmergencyKey`),
    /// held only by this run, so a cancel or a failure forgets it.
    func addDeviceWithEmergencyKey(_ key: KeyShare? = nil) {
        guard let identity, let stored, let emergency = key ?? emergencyShare, device != nil else { return }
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
                let g = try await auth.authenticate(reason: tr("Add a device"))
                g.invalidate()
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                let added = try await AddDeviceHost.runWithEmergencyKey(
                    server: server, identity: identity, stored: stored, emergency: emergency, store: store,
                    decoyVault: decoyVault,
                    showQR: { qr in
                        Task { @MainActor in self.show(.showQR(title: tr("Scan with the new device"), qr: qr), id) }
                    },
                    working: {
                        Task { @MainActor in self.show(.working(title: tr("Adding the new device"), hint: nil, done: false), id) }
                    },
                    name: deviceName,
                    joined: self.joinHook(id))
                guard id == self.flow else { return }
                self.lock()
                // Opened again with the new device's partial (docs/APP-PROTOCOL.md "Ending unlocked"):
                // the list, or a one-device vault's new key first; left locked, as before.
                if let opened = added.opened {
                    let next = self.flow
                    do {
                        try await self.enterUnlocked(opened.stored, opened.unlocked, outcome: nil, grant: nil, next)
                        guard next == self.flow, self.device != nil else { return }
                        if one, let key = added.key {
                            self.setupKey = key
                            self.checkStored = opened.stored
                            self.screen = .emergencyForm(setup: true)
                        }
                        return
                    } catch { Log.net("add device: reopen: \(error)") }
                }
                // A one-device vault is a two-device vault now, with a new
                // emergency key: Save your emergency key, as a two-device
                // setup ends (the new device shows it too).
                if one, let key = added.key, let now = try? store.load(stored.slot, name: stored.name) {
                    self.setupKey = key
                    self.checkStored = now
                    self.screen = .emergencyForm(setup: true)
                    return
                }
                self.screen = .finished(title: tr("Device added"),
                                        hint: one ? tr("Your vault is on two devices now, and your old code and key no longer open it")
                                            : two ? tr("Your vault has two devices again. Export a new emergency key with both of them")
                                                  : tr("Add your third device the same way, then export a new emergency key"))
            } catch {
                // A run that failed after this device saved its new share
                // (the last message did not reach the new device): the open
                // vault and the key in memory are from before it. Lock.
                let changed = await Task.detached {
                    (try? store.load(stored.slot, name: stored.name))?.share.epoch() != stored.share.epoch()
                }.value
                if changed, id == self.flow, self.stored?.slot.tag() == stored.slot.tag() {
                    self.lock()
                    self.screen = .failed(FailureText.describe(error))
                    return
                }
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
        // One device: share 4 is always the QR code.
        if oneStep != nil, case .picture = form { return }
        switch form {
        case .qr(let passphrase):
            guard let text = try? EmergencyKeys.seal(key, decoyEpoch: 0, passphrase: passphrase, name: stored.name) else { return }
            keyCheck = check
            shownKeyQR = text
            screen = .emergencyKey(qr: text)
        case .picture:
            // The picture key setup made (an older host sends none). Gone if
            // the other device made the picture, or the connection closed.
            guard let picture = setupPicture else {
                if let link = pictureLink {
                    keyCheck = check
                    if let by = link.madeOn {
                        pictureMadeOn = by
                        screen = .pictureMadeOn(by)
                        receivingPicture = !link.closed
                        showReceivedPicture(from: link)
                    } else if link.closed {
                        screen = .noPictureHere(hint: PictureKeyLink.Copy.makeItOn(host: link.hostName, setup: true))
                    }
                }
                return
            }
            keyCheck = check
            showPictureChoice(picture)
        }
    }

    /// One-device key screens, Make key: share 4 as the QR code under the
    /// passphrase (in the decoy vault, a QR of the same kind holding nothing).
    private func makeOneQRKey(_ form: EmergencyForm) {
        guard oneStep == .qr, screen == .emergencyForm(setup: true), let stored = checkStored ?? stored,
              case .qr(let passphrase) = form,
              let text = try? EmergencyKeys.sealCode(setupKey, spare: setupSealedSpare, decoyEpoch: oneDecoyEpoch,
                                                      passphrase: passphrase, name: stored.name)
        else { return }
        keyCheck = oneCheck ?? EmergencyCheck(share: stored.share, decoyEpoch: 0)
        shownKeyQR = text
        screen = .emergencyKey(qr: text)
    }

    /// One-device key screens, Next on the QR code: the picture key (share 5).
    func showPictureKey() {
        guard oneStep == .qr, keyCheck != nil, let picture = setupPicture else { return }
        oneStep = .picture
        showPictureChoice(picture)
    }

    /// Check key, on the key screen: Check your emergency key. One device:
    /// the QR code first, then the picture key.
    func startKeyCheck() {
        guard keyCheck != nil else { return }
        checkError = nil
        if let step = oneStep, step == .qr || step == .picture { oneStep = step == .picture && setupWatch ? .checkPicture : .checkQR }
        screen = .checkKey(text: nil)
    }

    /// The check screen reads back the picture (not the QR) first.
    var checkingPicture: Bool {
        if let restoring { return !restoring.firstPicture }
        if let oneStep { return oneStep == .checkPicture }
        return pictureToHide != nil || pictureMadeOn != nil
    }

    /// Show key again: back to the key as it was shown.
    func showKeyAgain() {
        guard keyCheck != nil else { return }
        checkError = nil
        if pictureToHide != nil || (pictureFrom != nil && keyPicture != nil) { screen = .emergencyPicture }
        else if let by = pictureMadeOn { screen = .pictureMadeOn(by) }
        else if let q = shownKeyQR { screen = .emergencyKey(qr: q) }
    }

    /// Cancel on the check's camera: back to the choice.
    func leaveCheckScan() {
        guard screen == .checkScan else { return }
        if keyCheck != nil { startKeyCheck(); return }
        checkError = nil
        screen = .checkKey(text: nil)
    }

    /// Scan, on the check: the camera, for a printed QR code.
    func scanForCheck() {
        guard readingKey else { return }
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
            checkError = tr("That isn't this vault's key")
            screen = .checkKey(text: nil)
        }
    }

    /// Choose image or a drop, on the check: the QR's image (then its
    /// passphrase) or the picture.
    func checkImage(_ data: Data) {
        guard readingKey else { return }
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

    /// The scanned QR code's passphrase, on the check.
    func checkPassphrase(_ text: String, passphrase: String) {
        guard readingKey, screen == .checkKey(text: text) else { return }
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
        if restoring != nil { restoreWith(key, picture: picture); return }
        if replacing != nil { replaceWith(key); return }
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
        // A picture key's check counts on the other devices too.
        if picture { pictureLink?.keyChecked() }
        endKeyCheck()
        keyPicture = nil
        screen = .finished(title: tr("Emergency key checked"), hint: tr("Your vault is ready"))
    }

    /// One device: the key read back must be the one asked for (the QR code,
    /// then the picture key). Each clears its own flag; after both, Back up
    /// your vault.
    /// The kind is how the key was read: a picture is the picture key, a QR
    /// (scanned, or its image) the QR code; the decoy's keys too.
    private func passOneDeviceCheck(picture spare: Bool, step: OneKeyStep) {
        guard spare == (step == .checkPicture) else {
            checkError = spare ? tr("That's your picture key. Check your QR code here.")
                               : tr("That's your QR code. Check your picture key here.")
            screen = .checkKey(text: nil)
            return
        }
        checkError = nil
        if !spare, !setupWatch {
            oneStep = .checkPicture
            screen = .checkKey(text: nil)
            return
        }
        // Both checked: only now is the vault (or its new share) saved; until
        // then the keys are the only way in.
        endKeyCheck(keepVault: true)
        keyPicture = nil
        if pendingKeys != nil { commitNewKeys() } else if pendingRestore != nil { commitRestore() } else if pendingAlone != nil { commitAlone() } else {
            // The spare of a phone + watch + code setup, whose vault is saved and open.
            watchSetupDone()
        }
    }

    /// Settings, Make a new code and key (one-device vault; docs/APP-UI.md "Settings"):
    /// this device and the key it was opened with make a new code and key, here.
    /// The vault locks first (its open copy would save the old share over
    /// the new one); the new share is saved only once the new code and key are
    /// checked. The decoy vault shows keys of the same look and saves nothing.
    /// `removing`: a co-signer that the new keys leave out, gone once they are saved.
    func makeNewKeys(removing: UInt8? = nil) {
        if oneDeviceVault, emergencyShare == nil {
            needsCode(removing == nil ? tr("Making new keys needs it") : tr("Removing your watch needs it")) { $0.makeNewKeys(removing: removing) }
            return
        }
        guard let stored, let key = emergencyShare, device != nil, stored.isOneDevice else { return }
        let auth = self.auth
        lock()
        let id = begin()
        screen = .working(title: tr("Making new keys"), hint: nil, done: false)
        task = Task {
            do {
                let g = try await auth.authenticate(reason: tr("Make a new code and key"))
                g.invalidate()
                let made = stored.isDecoy ? nil : try await Task.detached(priority: .userInitiated) {
                    try OneDeviceKeys.reshare(stored, key: key)
                }.value
                guard id == self.flow else { return }
                self.pendingKeys = (stored, made?.share)
                self.pendingRemoval = removing
                self.newKeysReopen = made?.key ?? key
                self.setupKey = made?.key
                // The decoy vault: a picture key of the same kind, sealing nothing.
                let picture = made?.picture ?? HiddenPicture.decoy()
                self.setupPicture = picture
                self.setupSealedSpare = made?.sealedSpare
                self.oneDecoyEpoch = made == nil ? stored.share.epoch() + 1 : 0
                self.oneCheck = EmergencyCheck(share: made?.share, decoyEpoch: self.oneDecoyEpoch,
                                               decoyPicture: made == nil ? picture : nil)
                self.checkStored = stored
                self.oneStep = .qr
                self.screen = .emergencyForm(setup: true)
            } catch {
                self.fail(error, id)
            }
        }
    }

    /// Both new keys are checked: the new share is saved (nothing in the
    /// decoy vault) and the old code and key stop working.
    func commitNewKeys() {
        guard let (stored, share) = pendingKeys else { return }
        pendingKeys = nil
        let removing = pendingRemoval
        pendingRemoval = nil
        let reopen = newKeysReopen
        newKeysReopen = nil
        if let share {
            do { try OneDeviceKeys.commit(stored, share: share, store: store) } catch {
                fail(error, flow)
                return
            }
        }
        if let removing { cosignerRemoved(removing, decoy: stored.isDecoy) }
        // Opened again with the new code's share (in the decoy vault, the key it was opened
        // with), as before Make a new code and key locked it (docs/APP-PROTOCOL.md "Ending unlocked").
        if let reopen, let now = EndUnlocked.reloaded(stored, store: store),
           let unlocked = EndUnlocked.open(now, with: try? reopen.partialUnlock(challenge: try now.vault.unlockChallenge()))?.unlocked {
            let id = begin()
            task = Task {
                do {
                    try await self.enterUnlocked(now, unlocked, outcome: nil, grant: nil, id)
                    guard id == self.flow, self.device != nil else { return }
                    self.emergencyShare = reopen
                    self.openedWithEmergency = true
                } catch {
                    self.fail(error, id)
                }
            }
            return
        }
        screen = .finished(title: tr("New code and key checked"), hint: tr("Your old code and key no longer open the vault"))
    }

    /// Phone + watch + code, Make a spare key: share 5's picture key, made with the code.
    func makeWatchSpare() {
        guard screen == .spareKey, let picture = watchSpare, let stored, device != nil else { return }
        keyCheck = EmergencyCheck(share: stored.share, decoyEpoch: 0)
        checkStored = stored
        setupPicture = picture
        oneStep = .picture
        showPictureChoice(picture)
    }

    /// The spare is checked, or passed over.
    func watchSetupDone() {
        setupWatch = false
        watchSpare = nil
        screen = .keepBackup
    }

    /// A one-device vault opened with the watch: what changes its keys needs
    /// the code's share, so it locks and asks for the code, then goes on with `then`.
    func needsCode(_ hint: String, then: @escaping (AppModel) -> Void) {
        lock()
        afterCode = then
        _ = begin()
        screen = .codeOpen(title: tr("Scan your code"), hint: hint, name: nil)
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
        if !keepVault { pendingKeys = nil; newKeysReopen = nil; pendingRemoval = nil }
        if !keepVault, let p = pendingRestore { p.grant.invalidate(); pendingRestore = nil }
        oneCheck = nil
        oneDecoyEpoch = 0
        setupKey = nil
        setupPicture = nil
        setupSealedSpare = nil
        pictureToHide = nil
        pictureError = nil
        // Live only: K goes with the key screens, and the connections close.
        pictureLink?.end()
        pictureLink = nil
        pictureMadeOn = nil
        // A picture another device sent goes with them too.
        if pictureFrom != nil { keyPicture = nil }
        pictureFrom = nil
        receivingPicture = false
        checkIfMadeHere = nil
        oneStep = nil
        keyCheck = nil
        checkStored = nil
        shownKeyQR = nil
        checkError = nil
    }

    // MARK: two-device vaults: replace a lost device (docs/SPEC.md 6.37)

    /// Replace device on a lost device's card. A two-device vault opened as
    /// usual reads the emergency key first; any other vault runs Add device.
    func replaceDevice(_ lost: DeviceBehind) {
        guard let stored, device != nil else { return }
        switch stored.replaceLost(openedWithKey: emergencyShare != nil) {
        case .emergencyKey: replaceWithEmergencyKey(lost: lost)
        case .addDevice: addDevice()
        }
    }

    /// A two-device vault's lost device: this device and the emergency key
    /// stand in for it. The check screens read the key (its QR, then its
    /// passphrase, or its picture); the vault is open, so no name is asked.
    /// The decoy vault runs the same screens: its share is the real one, so
    /// a real key reads as in the real vault, any other says the key no
    /// longer opens the vault, and Add device ends as it does there.
    func replaceWithEmergencyKey(lost: DeviceBehind) {
        guard let stored, device != nil, stored.isTwoDevice, emergencyShare == nil else { return }
        _ = begin()
        replacing = ReplaceRead(device: lost.id, name: lost.name)
        checkError = nil
        screen = .checkKey(text: nil)
    }

    /// Cancel while the key is read: back to the vault, nothing changed.
    func cancelReplace() {
        guard replacing != nil else { return }
        done()
    }

    /// The key is read: checked against this device's share as the locked
    /// home's key does (a revoked or another vault's key says so here), then
    /// Add device with it. The key's share goes only to that run.
    private func replaceWith(_ key: EmergencyKey) {
        guard checkingKey, replacing != nil, let stored, device != nil else { return }
        let share: KeyShare
        do { (_, share) = try EmergencyKeys.unlock(stored, with: key) } catch {
            checkError = FailureText.describe(error)
            screen = .checkKey(text: nil)
            return
        }
        addDeviceWithEmergencyKey(share)
    }

    // MARK: one-device vaults: restore on a new device (docs/SPEC.md 6.27)

    /// The check screens read a key: a key check, or a restore's other key.
    var readingKey: Bool { keyCheck != nil || restoring?.backup != nil || replacing != nil }

    /// No vault here, Choose backup: the file's head is read and kept; then
    /// the other key, on the check screens.
    func restoreBackupChosen(_ url: URL) {
        guard restoring != nil, device == nil else { return }
        checkError = nil
        Task {
            do {
                let head = try await Task.detached(priority: .userInitiated) { try VaultBackup.head(of: url) }.value
                guard self.restoring != nil, self.screen == .restoreOffer else { return }
                self.restoring?.backup = url
                self.restoring?.head = head
                self.screen = .checkKey(text: nil)
            } catch {
                self.checkError = RestoreOnNewDevice.describe(error)
            }
        }
    }

    /// Cancel on No vault here, or on reading the other key.
    func cancelRestore() {
        restoring = nil
        checkError = nil
        screen = resting
    }

    /// The other key is read: the approval, then the vault opens from the
    /// backup and the code and the key, and is reshared to a new code and key, all in
    /// memory. The one-device setup's key screens follow; the vault is
    /// saved only once the new code and key are checked (`commitRestore`).
    private func restoreWith(_ key: EmergencyKey, picture: Bool) {
        guard let r = restoring, let head = r.head, let url = r.backup, let identity, device == nil else { return }
        guard picture != r.firstPicture else {
            checkError = picture ? tr("That's the same key. Use your QR code") : tr("That's the same code. Use your picture key")
            screen = .checkKey(text: nil)
            return
        }
        let id = begin()
        screen = .working(title: tr("Restoring"), hint: nil, done: false)
        task = Task {
            var grant: AuthGrant?
            do {
                let (g, found) = try await self.open(r.name, reason: tr("Restore {0}?", r.name))
                grant = g
                guard found.vault == nil else { throw RestoreError.vaultHere }
                // (Into the home in front now: the vault its other home holds is refused before any new key is made.)
                let main = self.store.main
                let p = try await Task.detached(priority: .userInitiated) {
                    try RestoreOnNewDevice.prepare(head: head, r.first, key, identity: identity, name: r.name,
                                                   slot: found.slot, decoySlot: found.decoySlot, main: main)
                }.value
                guard id == self.flow else { g.invalidate(); return }
                self.restoring = nil
                self.pendingRestore = (p, g, url)
                self.setupKey = p.made.key
                self.setupPicture = p.made.picture
                self.setupSealedSpare = p.made.sealedSpare
                self.oneDecoyEpoch = 0
                self.oneCheck = EmergencyCheck(share: p.made.share, decoyEpoch: 0)
                self.checkStored = p.stored
                self.oneStep = .qr
                self.screen = .emergencyForm(setup: true)
            } catch {
                grant?.invalidate()
                guard id == self.flow else { return }
                if error is AuthCancelled || error is CancellationError {
                    self.screen = .checkKey(text: nil)
                    return
                }
                // Back to the other key, saying why (another backup, or keys
                // that are not a pair, can be tried from here).
                self.checkError = RestoreOnNewDevice.describe(error)
                self.screen = .checkKey(text: nil)
            }
        }
    }

    /// Both new keys are checked: the vault is saved as id 1 and opens here,
    /// with the new QR code in memory (as after setup); then the backup's
    /// files, then the list.
    func commitRestore() {
        guard let (p, grant, url) = pendingRestore, device == nil else { return }
        pendingRestore = nil
        let id = begin()
        let store = self.store
        screen = .working(title: tr("Restoring"), hint: nil, done: false)
        task = Task {
            do {
                try RestoreOnNewDevice.commit(p, store: store)
                self.adoptFirstVault(p.stored, in: store)
                try await self.enterUnlocked(p.stored, p.unlocked, outcome: nil, grant: grant, id)
                guard id == self.flow, self.device != nil else { return }
                self.emergencyShare = p.made.key
                self.openedWithEmergency = true
                if p.files > 0, let line = await self.restoreBackup(.success(url)) { self.notice = line }
            } catch {
                self.fail(error, id)
            }
        }
    }
}

/// Replace device, while the emergency key is read: the lost device.
struct ReplaceRead {
    let device: UInt8
    let name: String
}

/// Restore on a new device: what is known before the vault opens.
struct RestoreRead {
    let name: String
    /// The key the vault name was typed for, and whether it was the picture.
    let first: EmergencyKey
    let firstPicture: Bool
    var backup: URL?
    var head: Data?
}

enum RestoreError: Error, LocalizedError {
    case vaultHere
    var errorDescription: String? { tr("A vault with this name is already on this device") }
}
