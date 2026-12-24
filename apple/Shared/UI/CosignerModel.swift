// Co-signers in the app model (docs/APP-UI.md "Co-signers"): the iPhone's
// watch, asked at an unlock and for a 2FA code, and the run that adds it;
// and, on any device, taking part when another one adds a co-signer.
import Foundation
import SwiftUI

/// The paired watch, as the iPhone app gives it (`Phone/`); none on a Mac.
protocol WatchPort: AnyObject {
    var link: WatchLink { get }
    var radio: NearRadio { get }
    /// The watch app is running and takes messages.
    var reachable: Bool { get }
    /// A watch is paired; and Vulti is on it.
    var hasWatch: Bool { get }
    var hasWatchApp: Bool { get }
    /// Starts it; `changed` on any change of the above.
    func activate(changed: @escaping @Sendable () -> Void)
}

/// What the Co-signers page and the asks show.
struct CosignerRow: Identifiable, Equatable {
    let id: UInt8
    let name: String
    let detail: String
    /// Its share is from before the last key change: it helps no more until added again.
    let leftOut: Bool
    /// Nothing it holds opens the vault any more: Remove needs no key change.
    let dead: Bool
}

extension AppModel {
    /// Once, when this device's identity is loaded.
    func setUpCosigner() {
        guard let watch = platform.watch, let identity, cosign == nil else { return }
        do {
            let c = try CosignPhone(link: watch.link, identity: identity, main: store.main, radio: watch.radio, name: platform.deviceName)
            c.onChange { [weak self] in Task { @MainActor in self?.cosignChanged() } }
            watch.link.onDeclined { [weak self] in Task { @MainActor in self?.cosignDeclined() } }
            cosign = c
            CosignPhone.current = c
        } catch { Log.net("co-signer: \(error)"); return }
        watch.activate { [weak self] in Task { @MainActor in self?.watchReach() } }
        watchReach()
    }

    /// The watch came within reach or left it, or this app came to the front or left it.
    func watchReach() {
        guard let watch = platform.watch, let cosign else { return }
        cosign.setActive(watch.reachable && cosignFront)
        if addingToWatch, let id = cosignFlow, id == flow { show(watchStep, id) }
        cosignChanged()
    }

    private func cosignChanged() {
        cosignVersion += 1
        sendCosignPieces()
    }

    /// The vault's 2FA pieces to the watch, while the real vault is open here.
    func sendCosignPieces() {
        guard let cosign, let device, let stored, !stored.isDecoy, store.isVault(stored.vault) else { return }
        let unlocked = device.session.unlocked, entries = contents.entries, me = stored.deviceId, main = store.main
        let vaultKey = stored.vaultPublicKey
        let before = cosignPieces
        before?.cancel()
        cosignPieces = Task.detached(priority: .utility) {
            await before?.value
            if !Task.isCancelled { cosign.sendPieces(unlocked, entries: entries, me: me, of: main, vaultKey: vaultKey) }
        }
    }

    // MARK: unlock

    /// Unlock, before the code shows: the watch's answer, or nil after at
    /// most `Cosign.wait` seconds. Real or decoy, the same.
    func unlockWithCosigner(_ stored: StoredVault, _ id: Int) async -> UnlockedVault? {
        guard let cosign, platform.watch?.reachable == true, let first = cosign.candidates(stored).first else { return nil }
        show(.working(title: tr("Asking {0}", first.name), hint: nil, done: false), id)
        guard let got = await cosign.unlock(stored), id == flow else { return nil }
        noteCosigner(got.cosigner.id)
        show(.working(title: tr("Unlocked with {0} ({1})", got.cosigner.name, got.near == "uwb" ? "UWB" : "Bluetooth"), hint: nil, done: true), id)
        try? await Task.sleep(nanoseconds: 700_000_000)
        return got.unlocked
    }

    /// "Helped <time>".
    func noteCosigner(_ id: UInt8) {
        var used = store.main.rosterValue("cosign_used") as? [String: Any] ?? [:]
        used[String(id)] = Int(VaultOps.now())
        store.main.setRosterValue("cosign_used", used)
        cosignVersion += 1
    }

    // MARK: Add device, Apple Watch

    /// Add device can offer the watch: an iPhone with one paired, in its main
    /// vault (the decoy vault looks the same), that does not help it yet.
    var canAddWatch: Bool {
        guard cosign != nil, platform.watch?.hasWatch == true, let stored, stored.isDecoy || store.isVault(stored.vault) else { return false }
        return !cosigners.contains { !$0.leftOut }
    }

    /// Add device: what to add, when there is a watch to choose; else a device.
    func askAddDevice() {
        guard device != nil else { return }
        if canAddWatch { screen = .addDeviceChoice } else { addDevice() }
    }

    var cosigners: [CosignerRow] {
        let used = store.main.rosterValue("cosign_used") as? [String: Any] ?? [:]
        let epoch = stored?.share.epoch()
        let hidden = stored?.isDecoy == true ? decoyRemoved : []
        return CosignerBook.live(store.main.keptCosigners()).filter { !hidden.contains($0.id) }.map { e in
            let out = epoch.map { $0 != e.epoch } ?? false
            let at = (used[String(e.id)] as? NSNumber)?.doubleValue
            return CosignerRow(id: e.id, name: e.name,
                               detail: out ? tr("Left out by a key change") : at.map { tr("Helped {0}", Date(timeIntervalSince1970: $0).ago) } ?? tr("Not used yet"),
                               leftOut: out, dead: epoch.map { e.epoch < $0 } ?? false)
        }
    }

    // MARK: Remove

    /// Settings, Remove on the watch's row, confirmed. Its share stops
    /// working only when the vault's keys change without it, so this is
    /// Export emergency key (`form`) with every device, or, in a one-device
    /// vault, Make a new code and key. One an earlier key change left out
    /// just goes.
    func removeCosigner(_ c: CosignerRow, form: EmergencyForm? = nil) {
        guard device != nil else { return }
        if c.dead { cosignerRemoved(c.id, decoy: stored?.isDecoy == true); return }
        if oneDeviceVault { makeNewKeys(removing: c.id) } else if let form { exportEmergencyKey(form, removing: c.id) }
    }

    /// The keys have changed without it: it is asked nothing more, here or,
    /// by the gossip, on the vault's other devices. The decoy vault only
    /// stops listing it.
    func cosignerRemoved(_ id: UInt8, decoy: Bool) {
        if decoy { decoyRemoved.insert(id) } else {
            store.main.keepCosigners(CosignerBook.removing(id, from: store.main.keptCosigners()))
            cosign?.removed(id)
            device?.cosignersChanged()
        }
        cosignVersion += 1
    }

    private var watchStep: Screen {
        platform.watch?.hasWatchApp == false
            ? .working(title: tr("Install Vulti on your watch"), hint: tr("On your iPhone: the Watch app, under Available Apps"), done: false)
            : platform.watch?.reachable == true
            ? .working(title: tr("Answer on your watch"), hint: tr("Keep Wrist Detection on, so your watch locks when you take it off"), done: false)
            : .working(title: tr("Open Vulti on your watch"), hint: tr("It goes on by itself"), done: false)
    }

    /// Add device, Apple Watch: the question goes to the watch over its
    /// link. The new key piece takes a second member: the emergency key while
    /// it is held here (a one-device vault, or one opened with it), or the
    /// other device over the link the unlock left open, with nothing to do
    /// on it, or, with no such link, that device after a scan. No key
    /// changes: nothing locks. `setup`: the watch step of a new vault.
    func addCosigner(setup: Bool = false) {
        guard let identity, let stored, let device, let cosign else { return }
        let key = emergencyShare
        if stored.isOneDevice, key == nil { needsCode(tr("Adding your watch needs it")) { $0.addCosigner() }; return }
        let id = begin()
        cosignFlow = id
        let deviceName = platform.deviceName, auth = self.auth, main = store.main
        let decoy = contents.decoy.flatMap { try? Vault.fromBytes(bytes: $0.vault) }
        let entries = contents.entries, unlocked = stored.isDecoy ? nil : device.session.unlocked
        let links = device.openLinks
        screen = .working(title: "", hint: nil, done: false)
        task = Task {
            defer { if id == cosignFlow { cosign.host(nil); addingToWatch = false; cosignFlow = nil } }
            do {
                // At setup the user has just been checked.
                if !setup { try await auth.authenticate(reason: tr("Add your watch")).invalidate() }
                let server = try HostServer(bonjourName: deviceName)
                self.server = server
                _ = try await server.start()
                cosign.host(server)
                let added = try await CosignHost.run(
                    server: server, identity: identity, stored: stored, name: deviceName, decoy: decoy,
                    entries: entries, unlocked: unlocked, kept: main.keptCosigners(), links: links, key: key,
                    showOtherQR: { qr in
                        Task { @MainActor in
                            self.show(.showQR(title: tr("Scan with your other device"), qr: qr), id)
                            if id == self.flow { self.askScan("add") }
                        }
                    },
                    showQR: { text in
                        Task { @MainActor in
                            guard id == self.flow else { return }
                            self.endScanAsk()
                            self.addingToWatch = true
                            cosign.sendOffer(text)
                            self.show(self.watchStep, id)
                        }
                    })
                keepCosigner(added.entry)
                guard id == flow else { return }
                stopFlow()
                cosign.host(nil)
                cosign.connect()
                screen = setup ? .spareKey
                    : .finished(title: tr("{0} added", added.entry.name), hint: tr("It helps you unlock while it's near and showing Vulti"))
            } catch {
                guard setup, id == self.flow else { self.fail(error, id); return }
                stopFlow()
                screen = .addWatch(why: (error as? ProtocolError) == .denied ? nil : FailureText.describe(error))
            }
        }
    }

    /// Cancel on the watch.
    private func cosignDeclined() {
        guard addingToWatch, let id = cosignFlow, id == flow else { return }
        if setupWatch { done() } else { fail(ProtocolError.denied, id) }
    }

    /// Kept beside the main vault.
    func keepCosigner(_ entry: CosignerEntry) {
        store.main.keepCosigners(CosignerBook.adding(entry, to: store.main.keptCosigners()))
        device?.cosignersChanged()
        cosignVersion += 1
    }
}

extension CosignPhone {
    /// The app's one, for the code rows of a locked Get. Nil on a Mac.
    @MainActor static var current: CosignPhone?
}
