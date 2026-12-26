// Every screen of docs/APP-UI.md, the same code on Mac and iPhone.
import Combine
import QuickLook
import SwiftUI
import UniformTypeIdentifiers

/// What the root content is drawn for: a new screen, another home in
/// front, or another colour is a new view.
private struct ScreenId<K: Hashable>: Hashable {
    let kind: K
    let home: Int
    let colour: HomeColour
}

struct RootView: View {
    @ObservedObject var model: AppModel
    /// Files are being dragged over the window.
    @State private var dropping = false

    var body: some View {
        VStack(spacing: 0) {
            // No Secure Enclave (the Simulator, or a fallback): a line of its own
            // above the screen, so it never covers a button. Not a safeAreaInset:
            // that leaves a navigation bar where it is, under the label.
            if model.keyStorage == .software {
                Text(tr("software key"))
                    .font(.caption2)
                    .foregroundStyle(Palette.review)
                    .frame(maxWidth: .infinity, alignment: .trailing)
                    .padding(.horizontal, 16)
                    .padding(.vertical, 4)
                    .background(Palette.surface.ignoresSafeArea(edges: .top))
                    .allowsHitTesting(false)
                    .accessibilityIdentifier("softwareKey")
            }
            ZStack(alignment: .topTrailing) {
                // A new screen fades through with a slight zoom; updates to the
                // same screen (a step's title, a result) do not animate here.
                content.frame(maxWidth: .infinity, maxHeight: .infinity)
                    .vultiTheme()
                    // The whole app wears the colour of the home in front: a
                    // change of home or colour draws every view again.
                    .id(ScreenId(kind: model.screen.kind, home: model.home.number, colour: model.homeColour))
                    .transition(.asymmetric(insertion: .opacity.combined(with: .scale(scale: 0.97)),
                                            removal: .opacity))
                // Locked: a drop is saved now, into the inbox; the window says so while files hover.
                if dropping && model.screen == .locked && model.hasVault && !model.checkingKey {
                    LockedDropTarget().transition(.opacity)
                }
            }
            .animation(.smooth(duration: 0.3), value: model.screen.kind)
        }
        // After a second vault is added, and from Settings: its colour.
        .sheet(isPresented: $model.pickingColour, onDismiss: { model.colourPicked() }) { ColourPicker(model: model) }
        // The launch self-check (AppModel.applyIdentityCheck): this device's
        // key is gone or is not the one its other devices pinned.
        .safeAreaInset(edge: .top) {
            if let problem = model.identityProblem {
                VStack(spacing: 8) {
                    Text(problem)
                        .font(.callout)
                        .foregroundStyle(Palette.review)
                        .multilineTextAlignment(.center)
                    if model.identityLost {
                        Button(tr("Make a new key")) { model.makeNewIdentity() }.buttonStyle(WordStyle())
                    }
                }
                .frame(maxWidth: .infinity)
                .padding(.horizontal, 16)
                .padding(.vertical, 10)
                .background(Palette.surfaceContainerHigh)
                .accessibilityIdentifier("identityProblem")
            }
        }
        // "Allow for 15 minutes" in force (SPEC.md 6.31): shown on every screen, with End.
        .safeAreaInset(edge: .bottom) {
            if !model.sshAllowances.isEmpty {
                VStack(spacing: 8) { ForEach(model.sshAllowances) { SshAllowanceBanner(allowance: $0) } }
                    .padding(.horizontal, 16)
                    .padding(.vertical, 10)
                    .background(Palette.surfaceContainerHigh)
            }
        }
        #if os(iOS)
        // Codes, pairing and key work: the phone does not dim and lock meanwhile.
        .onChange(of: model.keepsAwake, initial: true) { _, on in UIApplication.shared.isIdleTimerDisabled = on }
        #endif
        .sheet(item: Binding(get: { model.screen == .unlocked ? nil : model.draft },
                             set: { if $0 == nil { model.finishDraft(saved: false) } })) { d in
            // Locked: Site, Username, Password, Notes, Save.
            EntryForm(model: model, editing: nil, draft: d, locked: true).vultiTheme()
        }
        // One file dropped on the locked app: Label and Notes, then into the inbox.
        .sheet(item: Binding(get: { model.screen == .unlocked ? nil : model.fileDraft },
                             set: { if $0 == nil { model.fileDraft = nil } })) { d in
            FileForm(model: model, draft: d, editing: nil, locked: true).vultiTheme()
        }
        #if os(macOS)
        // An agent asks which logins it may change (AgentRotation.swift).
        .sheet(item: Binding(get: { model.agentAsk }, set: { if $0 == nil && model.agentAsk != nil { model.answerAgent(nil) } })) {
            AgentAccessSheet(model: model, ask: $0).vultiTheme()
        }
        #endif
        // Another device asks this one to sign with an SSH key (SPEC.md 6.31): locked or not.
        .sheet(item: Binding(get: { model.sshAsk }, set: { if $0 == nil, model.sshAsk != nil { model.answerSsh(.decline) } })) { ask in
            SshAskSheet(model: model, ask: ask).vultiTheme(model.colour(ofHome: ask.home))
        }
        // Another device did a Get for a login whose code needs two devices (SPEC.md 6.23).
        .sheet(item: Binding(get: { model.codeAsk }, set: { if $0 == nil, model.codeAsk != nil { model.closeCodeAsk() } })) { ask in
            CodeAskSheet(model: model, ask: ask).vultiTheme(model.colour(ofAsk: ask.mark))
        }
        // A member asks for a login's code (SPEC.md 6.30); after the 2FA ask if one is open.
        .sheet(item: Binding(get: { model.codeAsk == nil ? model.memberAsk : nil },
                             set: { if $0 == nil, model.memberAsk != nil { model.dismissMemberAsk() } })) { ask in
            MemberAskSheet(model: model, ask: ask).vultiTheme(model.colour(ofAsk: ask.ask.mark))
        }
        // A bot asks for logins (SPEC.md 6.33), on the locked home: that one asks, and no more, until Review.
        .sheet(item: Binding(get: { model.codeAsk == nil && model.memberAsk == nil ? model.lockedAskShown : nil },
                             set: { if $0 == nil, model.lockedAskShown != nil { model.closeLockedAsk() } })) { ask in
            LockedLoginAskSheet(model: model, ask: ask).vultiTheme(model.colour(ofAsk: ask.ask.mark))
        }
        // The ask itself: on an unlocked device, or reviewed on a locked one; after the code asks.
        .sheet(item: Binding(get: { model.codeAsk == nil && model.memberAsk == nil ? model.loginAsk : nil },
                             set: { if $0 == nil, model.loginAsk != nil { model.closeLoginAsk() } })) { ask in
            LoginAskSheet(model: model, ask: ask).vultiTheme(model.colour(ofAsk: ask.ask.mark))
        }
        // Passwords > Export to app (and other apps' credential exchange).
        .onContinueUserActivity("ASCredentialExchangeActivity") { a in
            if let t = CredentialExchange.token(a) { model.receiveExchange(t) }
        }
        #if os(iOS)
        // otpauth:// setup links, files opened with Vulti (the share sheet,
        // Files), and a Vulti code from the Camera app (a vulti.org/c link);
        // the Mac gets the first two in its app delegate.
        .onOpenURL { url in
            if url.isFileURL { model.receiveFiles([url]) }
            else if let code = codeFromLink(url: url.absoluteString) { model.openCode(code) }
            else { model.receiveOtpauth(url) }
        }
        #endif
        // Files dragged onto the window: kept in the vault. On Scan, an
        // image: a code or an emergency key picture to read.
        .animation(.smooth(duration: 0.15), value: dropping)
        .onDrop(of: [.fileURL], isTargeted: $dropping) { providers in
            let scanning = model.screen == .scanning || model.screen == .keyOpen || model.checkingKey
            Task {
                var urls: [URL] = []
                for p in providers {
                    if let url = try? await p.loadItem(forTypeIdentifier: UTType.fileURL.identifier) as? URL { urls.append(url) }
                    else if let data = try? await p.loadItem(forTypeIdentifier: UTType.fileURL.identifier) as? Data,
                            let url = URL(dataRepresentation: data, relativeTo: nil) { urls.append(url) }
                }
                await MainActor.run {
                    if scanning, let url = urls.first {
                        let scoped = url.startAccessingSecurityScopedResource()
                        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                        if let data = try? Data(contentsOf: url) { model.scanImage(data) }
                    } else {
                        model.receiveFiles(urls)
                    }
                }
            }
            return true
        }
        .alert(tr("Error"), isPresented: Binding(get: { model.error != nil }, set: { if !$0 { model.error = nil } })) {
            Button(tr("OK")) { model.error = nil }
        } message: {
            Text(model.error ?? "")
        }
    }


    @ViewBuilder private var content: some View {
        switch model.screen {
        case .loading:
            ProgressView()
        case .vaultName(let create):
            VaultNameView(model: model, create: create)
        case .noSuchVault(let name):
            // Any device can create a vault and host its setup.
            ScrollView {
                VStack(spacing: 24) {
                    CreateVaultConfirm(model: model, name: name)
                }
                .padding(24)
                .frame(maxWidth: .infinity)
            }
        case .setupQR(let slot, let qr):
            VStack(spacing: 24) {
                if let j = model.join { JoinSteps(join: j) }
                Guide(title: slot == 2 ? tr("Scan with your second device") : tr("Scan with your third device"), hint: nil)
                QRImage(text: qr)
                Quiet(tr("Cancel")) { model.done() }
            }
            .padding(24)
        case .showQR(let title, let qr):
            VStack(spacing: 24) {
                if let j = model.join { JoinSteps(join: j) }
                Guide(title: title, hint: nil)
                QRImage(text: qr)
                Quiet(tr("Cancel")) { model.done() }
            }
            .padding(24)
        case .working(let title, let hint, let done):
            VStack(spacing: 24) {
                if let j = model.join {
                    JoinSteps(join: j)
                } else if let s = model.shareSend {
                    ShareSendGraph(send: s)
                } else if done {
                    Image(systemName: "checkmark.circle.fill").font(.system(size: 72)).foregroundStyle(.green).popIn()
                } else {
                    ProgressView().controlSize(.large)
                }
                Guide(title: title, hint: hint)
                Quiet(tr("Cancel")) { model.done() }
            }
            .padding(24)
        case .scanning:
            #if os(iOS)
            ZStack(alignment: .bottom) {
                QRScanner { model.scanned($0) }.ignoresSafeArea()
                VStack(spacing: 16) {
                    Text(tr("Point at the Vulti code"))
                        .font(.callout.weight(.medium))
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                    ScanPictureHint()
                    // Choose image on the left; an equal space on the right keeps Cancel centred.
                    HStack(spacing: 8) {
                        ChoosePictureButton(model: model, icon: true)
                        Button(tr("Cancel")) { model.done() }
                            .buttonStyle(SecondaryStyle(filled: true))
                        Color.clear.frame(width: 56, height: 56)
                    }
                }
                .padding(.bottom, 40)
            }
            #else
            VStack(spacing: 20) {
                Guide(title: tr("Hold the code up to the camera"), hint: tr("The code on your other device. Or drop an image here, or choose one."))
                QRScanner { model.scanned($0) }
                    .frame(width: 420, height: 315)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                HStack(spacing: 12) {
                    ChoosePictureButton(model: model)
                    Button(tr("Cancel"), role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
                }
                Hint(tr("An emergency key picture can't be scanned. Choose or drop the image instead."))
            }
            .padding(32)
            #endif
        case .keyOpen:
            // A one-device vault: the picture key opens it. The code is the
            // backup, for a lost key.
            VStack(spacing: 24) {
                Image(systemName: "key.horizontal.fill").font(.system(size: 48)).foregroundStyle(Palette.primary)
                #if os(iOS)
                Guide(title: tr("Open with your key"), hint: tr("Choose the picture key you saved"))
                #else
                Guide(title: tr("Open with your key"), hint: tr("Choose the picture key you saved, or drop it here"))
                #endif
                ChoosePictureButton(model: model, label: tr("Choose your key"))
                Button(tr("Cancel"), role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
                Quiet(tr("Lost your key? Use your code")) { model.scan() }
            }
            .padding(32)
        case .hosting(let qr):
            VStack(spacing: 24) {
                Guide(title: tr("Scan with your other device"))
                QRImage(text: qr)
                Button(tr("Cancel"), role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
            }
            .padding(32)
        case .sharing(let qr):
            VStack(spacing: 24) {
                Guide(title: tr("Scan with their device"), hint: tr("Only the first time. After that it updates on its own while both have Vulti open"))
                QRImage(text: qr)
                // For a device that cannot scan (an agent on a server, docs/REMOTE-AGENT.md):
                // the same code as text, answered while this stays on screen.
                HStack(spacing: 20) {
                    Button { Clipboard.copy(qr, secret: true) } label: { Label(tr("Copy code"), systemImage: "doc.on.doc") }
                    ShareLink(item: qr) { Label(tr("Send code…"), systemImage: "square.and.arrow.up") }
                }
                .buttonStyle(.press)
                .foregroundStyle(Palette.primary)
                Text(tr("Keep this open until they answer.")).font(.caption).foregroundStyle(.secondary)
                Button(tr("Cancel"), role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
            }
            .padding(32)
        case .shareAsk(let name):
            VStack(spacing: 24) {
                Badge(systemImage: "person.2.fill")
                Guide(title: tr("Share with {0}?", name))
                Primary(tr("Share")) { model.answerShare(true) }
                Button(tr("Don't"), role: .cancel) { model.answerShare(false) }.buttonStyle(SecondaryStyle())
            }
            .padding()
        case .refreshAsk(let name):
            VStack(spacing: 24) {
                Badge(systemImage: "key.horizontal.fill")
                Guide(title: tr("{0} will refresh its key", name), hint: tr("Its key changed. It opens the vault only if it holds its part."))
                Primary(tr("Continue")) { model.answerRefresh(true) }
                Button(tr("Cancel"), role: .cancel) { model.answerRefresh(false) }.buttonStyle(SecondaryStyle())
            }
            .padding()
        case .approve(let name):
            VStack(spacing: 24) {
                ProgressView().controlSize(.large)
                Guide(title: tr("Unlocking with {0}", name))
                Button(tr("Cancel"), role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
            }
            .padding()
        case .finished(let title, let hint):
            VStack(spacing: 24) {
                if let j = model.join {
                    JoinSteps(join: j)
                } else if let s = model.shareSend {
                    ShareSendGraph(send: s)
                } else {
                    Image(systemName: "checkmark.circle.fill").font(.system(size: 72)).foregroundStyle(.green).popIn()
                }
                Guide(title: title, hint: hint.isEmpty ? nil : hint)
                Primary(tr("Done")) { model.done() }
            }
            .padding()
        case .failed(let why):
            VStack(spacing: 24) {
                if let s = model.shareSend {
                    ShareSendGraph(send: s)
                } else {
                    Image(systemName: "xmark.circle.fill").font(.system(size: 72)).foregroundStyle(.red).popIn()
                }
                Guide(title: why)
                Primary(tr("Done")) { model.done() }
            }
            .padding()
        case .emergencyKey(let qr):
            EmergencyKeyScreen(qr: qr, model: model)
        case .emergencyPicture:
            EmergencyPictureScreen(model: model)
        case .pictureMadeOn(let by):
            PictureMadeElsewhereView(model: model, by: by)
        case .noPictureHere(let hint):
            NoPictureHereView(model: model, hint: hint)
        case .emergencyOpen(let text):
            EmergencyOpenView(model: model, text: text)
        case .emergencyForm(let setup):
            ExportEmergencyView(model: model, setup: setup,
                                cancel: { if setup { model.keyNotNow() } else { model.done() } }) { form in
                if setup { model.makeSetupKey(form) } else { model.exportEmergencyKey(form) }
            }
        case .checkKey(let text):
            CheckKeyView(model: model, text: text).id((text ?? "") + "\(model.oneStep.map { "\($0)" } ?? "")")
        case .keepBackup:
            KeepBackupView(model: model)
        case .secondDevice:
            SecondDeviceView(model: model)
        case .addDeviceChoice:
            AddDeviceChoiceView(model: model)
        case .addWatch(let why):
            AddWatchView(model: model, why: why)
        case .spareKey:
            SpareKeyView(model: model)
        case .codeOpen(let title, let hint, let name):
            CodeOpenView(model: model, title: title, hint: hint, name: name)
        case .restoreOffer:
            RestoreOfferView(model: model)
        case .checkScan:
            #if os(iOS)
            ZStack(alignment: .bottom) {
                QRScanner { model.checkScanned($0) }.ignoresSafeArea()
                VStack(spacing: 16) {
                    Text(tr("Point at the emergency key's QR"))
                        .font(.callout.weight(.medium))
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                    Button(tr("Cancel")) { model.leaveCheckScan() }
                        .buttonStyle(SecondaryStyle(filled: true))
                }
                .padding(.bottom, 40)
            }
            #else
            VStack(spacing: 20) {
                Guide(title: tr("Hold the key's QR up to the camera"), hint: tr("Or drop its image here."))
                QRScanner { model.checkScanned($0) }
                    .frame(width: 420, height: 315)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                Button(tr("Cancel"), role: .cancel) { model.leaveCheckScan() }.buttonStyle(SecondaryStyle())
            }
            .padding(32)
            #endif
        case .locked:
            if model.storageUnread { StorageUnread(model: model) } else { LockedHome(model: model) }
        case .unlocked:
            VaultList(model: model)
        }
    }
}

/// Vault names as typed: valid, and whether two typings are the same vault.
enum VaultNames {
    static func valid(_ s: String) -> Bool { (try? normalizeVaultName(name: s)) != nil }
    static func same(_ a: String, _ b: String) -> Bool {
        guard let x = try? normalizeVaultName(name: a), let y = try? normalizeVaultName(name: b) else { return false }
        return x == y
    }
    /// Both typed, and not the same: worth saying so.
    static func differ(_ a: String, _ b: String) -> Bool { !b.isEmpty && !same(a, b) }
}

/// "Choose your setup" (docs/APP-UI.md "Adding a vault"), Add vault's first
/// step: each setup drawn as its devices and keys joined by "+", with what
/// it means under them. The device in hand is drawn first: the computer in
/// every setup on a Mac, the phone on an iPhone. A tap goes on to the name.
/// 3 devices is the recommended one, in gold. The watch (a co-signer, SPEC.md
/// 6.35) is offered on iPhone only, and says "Soon" with none paired.
struct SetupChoice: View {
    var watch = false
    let pick: (_ devices: Int) -> Void

    /// Each setup: the devices it means (0: this phone and its watch), its pictures and its line.
    #if os(macOS)
    static let setups: [(devices: Int, symbols: [String], spoken: String, line: String)] = [
        (1, ["laptopcomputer", "key.horizontal.fill", "qrcode"], tr("This computer, a picture key and a QR code"),
         tr("Use the code or the key each time you open the vault")),
        (2, ["laptopcomputer", "iphone", "key.horizontal.fill"], tr("This computer, a phone and an emergency key"),
         tr("Plus an emergency key, if a device is lost")),
        (3, ["laptopcomputer", "iphone", "iphone"], tr("This computer and two phones"),
         tr("Recommended. Any two of them open the vault")),
    ]
    #else
    static let setups: [(devices: Int, symbols: [String], spoken: String, line: String)] = [
        (1, ["iphone", "key.horizontal.fill", "qrcode"], tr("This device, a picture key and a QR code"),
         tr("Use the code or the key each time you open the vault")),
        (0, ["iphone", "applewatch", "qrcode"], tr("This device, a watch and a QR code"),
         tr("Your watch opens the vault when it's near. The code is for when it can't")),
        (2, ["iphone", "iphone", "key.horizontal.fill"], tr("Two devices and an emergency key"),
         tr("Plus an emergency key, if a device is lost")),
        (3, ["iphone", "laptopcomputer", "iphone"], tr("This phone, a computer and another phone"),
         tr("Recommended. Any two of them open the vault")),
    ]
    #endif

    var body: some View {
        VStack(spacing: 12) {
            ForEach(Self.setups, id: \.devices) { s in
                let soon = s.devices == 0 && !watch
                SetupRow(symbols: s.symbols, line: s.line, recommended: s.devices == 3, soon: soon) { pick(s.devices) }
                    .accessibilityLabel("\(s.spoken). \(s.line)\(soon ? ". " + tr("Soon") : "")")
            }
        }
        .frame(maxWidth: 400)
    }
}

/// A setup's pictures joined by "+".
struct SetupPictures: View {
    let symbols: [String]
    var gold = true

    /// The pictures of the setup with `devices` devices.
    init(devices: Int) { symbols = SetupChoice.setups.first { $0.devices == devices }?.symbols ?? [] }
    init(symbols: [String], gold: Bool) { self.symbols = symbols; self.gold = gold }

    var body: some View {
        HStack(spacing: 10) {
            ForEach(Array(symbols.enumerated()), id: \.offset) { i, name in
                if i > 0 { Image(systemName: "plus").font(.caption.weight(.bold)).foregroundStyle(.secondary) }
                Image(systemName: name).font(.system(size: 24))
                    .frame(width: 38, height: 30)
                    .foregroundStyle(gold ? Palette.primary : Palette.onSurfaceVariant)
            }
        }
        .accessibilityHidden(true)
    }
}

/// One setup to tap: its pictures over its line; the recommended one is gold.
private struct SetupRow: View {
    let symbols: [String]
    let line: String
    let recommended: Bool
    let soon: Bool
    let pick: () -> Void

    var body: some View {
        Button(action: pick) {
            VStack(spacing: 8) {
                SetupPictures(symbols: symbols, gold: recommended)
                Text(line).font(.callout).foregroundStyle(.secondary).multilineTextAlignment(.center)
            }
            .padding(.horizontal, 16).padding(.vertical, 14)
            .frame(maxWidth: .infinity)
            .overlay(alignment: .topTrailing) {
                if soon {
                    Text(tr("Soon")).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                        .padding(.horizontal, 8).padding(.vertical, 3)
                        .background(Palette.surfaceContainerHigh, in: Capsule())
                        .padding(10)
                }
            }
            .background(recommended ? Palette.primary.opacity(0.16) : Palette.surface, in: RoundedRectangle(cornerRadius: 14))
            .overlay(RoundedRectangle(cornerRadius: 14).strokeBorder(recommended ? Palette.primary : Palette.outlineVariant.opacity(0.6),
                                                                     lineWidth: recommended ? 2 : 1))
            .contentShape(RoundedRectangle(cornerRadius: 14))
        }
        .buttonStyle(.plain)
        .disabled(soon)
        .opacity(soon ? 0.55 : 1)
    }
}

/// Under a new vault's name: it is the only way in.
struct NameWarning: View {
    var body: some View {
        Label(tr("This name can't be recovered"), systemImage: "exclamationmark.triangle.fill")
            .font(.callout.weight(.medium))
            .foregroundStyle(Palette.review)
            .frame(minHeight: 22)
    }
}

/// After Unlock found no vault: choose a setup, then create one with the
/// name just typed. The name is not shown; it is typed once more, unseen,
/// so a slip is caught.
struct CreateVaultConfirm: View {
    @ObservedObject var model: AppModel
    let name: String
    @State private var again = ""
    /// The setup tapped; nil while choosing.
    @State private var devices: Int?
    @FocusState private var focused: Bool

    var body: some View {
        if let devices {
            VStack(spacing: 14) {
                Guide(title: tr("Type the name again"), hint: nil)
                SetupPictures(devices: devices)
            }
            VStack(spacing: 14) {
                CapsuleField(icon: "key", prompt: tr("Vault name again"), text: $again, focused: $focused, secure: true)
                    .onSubmit(create)
                if VaultNames.differ(name, again) { Hint(tr("Names don't match")).frame(minHeight: 22) } else { NameWarning() }
            }
            .frame(maxWidth: 400)
            .onAppear { focused = true }
            VStack(spacing: 8) {
                Primary(tr("Create vault"), action: create).disabled(!VaultNames.same(name, again))
                Quiet(tr("Back")) { again = ""; self.devices = nil }
            }
        } else {
            Guide(title: tr("No vault on this device"), hint: tr("Create one with that name? Choose your setup"))
            SetupChoice(watch: model.platform.watch?.hasWatch == true) { devices = $0 }
            VStack(spacing: 8) {
                Button { model.scan() } label: { Label(tr("Scan instead"), systemImage: "qrcode.viewfinder") }
                    .buttonStyle(SecondaryStyle())
                Quiet(tr("Cancel")) { model.done() }
            }
        }
    }

    private func create() {
        guard let devices, VaultNames.same(name, again) else { return }
        model.createVault(name, devices: devices)
    }
}

extension AppModel.Screen {
    /// Which screen this is, ignoring what it shows.
    var kind: String {
        switch self {
        case .loading: "loading"
        case .vaultName(let create): "name\(create)"
        case .noSuchVault: "nosuch"
        case .setupQR(let slot, _): "setup\(slot)"
        case .showQR: "showqr"
        case .working: "working"
        case .scanning: "scanning"
        case .keyOpen: "keyopen"
        case .hosting: "hosting"
        case .approve: "approve"
        case .failed: "failed"
        case .finished: "finished"
        case .sharing: "sharing"
        case .shareAsk: "shareask"
        case .refreshAsk: "refreshask"
        case .addDeviceChoice: "adddevicechoice"
        case .addWatch: "addwatch"
        case .spareKey: "sparekey"
        case .codeOpen: "codeopen"
        case .emergencyKey: "emergencykey"
        case .emergencyPicture: "emergencypicture"
        case .pictureMadeOn: "picturemadeon"
        case .noPictureHere: "nopicturehere"
        case .emergencyOpen: "emergencyopen"
        case .emergencyForm(let setup): "emergencyform\(setup)"
        case .checkKey: "checkkey"
        case .checkScan: "checkscan"
        case .keepBackup: "keepbackup"
        case .secondDevice: "seconddevice"
        case .restoreOffer: "restoreoffer"
        case .locked: "locked"
        case .unlocked: "unlocked"
        }
    }
}

/// Setup and Add device: the run as numbered steps, one per device, under a
/// progress bar (docs/APP-UI.md "Joining"). A step ticks, with the device's
/// name, when that device joins (the new device in Add device once its key
/// pieces are handed out); the step under way shows a spinner.
struct JoinSteps: View {
    let join: JoinProgress

    var body: some View {
        let steps = join.steps
        let done = join.stepsDone
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                Text(done == steps.count ? tr("All {0} devices joined", steps.count) : tr("Step {0} of {1}", done + 1, steps.count))
                    .font(.subheadline.weight(.semibold))
                    .foregroundStyle(.secondary)
                ProgressView(value: Double(done), total: Double(steps.count))
                    .tint(Palette.primary)
                    .animation(.easeInOut(duration: 0.4), value: done)
            }
            ForEach(Array(steps.enumerated()), id: \.offset) { i, step in
                row(i + 1, step, of: steps.count)
            }
        }
        .frame(maxWidth: 300)
    }

    private func row(_ n: Int, _ step: JoinProgress.Step, of total: Int) -> some View {
        HStack(spacing: 12) {
            badge(n, step.state)
            VStack(alignment: .leading, spacing: 2) {
                Text(step.title)
                    .font(.body.weight(step.state == .next ? .regular : .medium))
                    .foregroundStyle(step.state == .next ? .secondary : .primary)
                    .lineLimit(1)
                    .truncationMode(.tail)
                if !step.detail.isEmpty {
                    Text(step.detail).font(.caption).foregroundStyle(.secondary)
                }
            }
            Spacer(minLength: 0)
            if step.state == .now { ProgressView().controlSize(.small) }
        }
        .animation(.smooth(duration: 0.3), value: step)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(tr("Step {0} of {1}", n, total) + ", " + step.title + (step.detail.isEmpty ? "" : ", " + step.detail))
    }

    private func badge(_ n: Int, _ state: JoinProgress.Step.State) -> some View {
        ZStack {
            Circle()
                .fill(state == .done ? Palette.primary : Color.clear)
                .overlay(Circle().stroke(state == .next ? Color.secondary.opacity(0.4) : Palette.primary, lineWidth: 2))
            if state == .done {
                Image(systemName: "checkmark").font(.system(size: 13, weight: .bold)).foregroundStyle(.white)
                    .transition(.scale.combined(with: .opacity))
            } else {
                Text("\(n)").font(.subheadline.weight(.semibold))
                    .foregroundStyle(state == .next ? Color.secondary : Palette.primary)
            }
        }
        .frame(width: 28, height: 28)
        .animation(.spring(response: 0.4, dampingFraction: 0.55), value: state)
    }
}

/// A tick or cross is news: it springs in.
struct PopIn: ViewModifier {
    @State private var shown = false
    func body(content: Content) -> some View {
        content
            .scaleEffect(shown ? 1 : 0.5)
            .opacity(shown ? 1 : 0)
            .onAppear { withAnimation(.spring(response: 0.4, dampingFraction: 0.55)) { shown = true } }
    }
}

extension View {
    func popIn() -> some View { modifier(PopIn()) }
}

/// The vault-name field. It never suggests a name, so nobody at the screen
/// learns one. Add vault warns that the name is the only way in.
struct VaultNameView: View {
    @ObservedObject var model: AppModel
    let create: Bool
    @State private var name = ""
    /// Add vault: the name again, since it is typed unseen and a slip
    /// would name the vault something nobody knows.
    @State private var again = ""
    /// Add vault: the setup tapped; nil while choosing.
    @State private var devices: Int?
    @FocusState private var focused: Bool
    @FocusState private var focusedAgain: Bool

    var body: some View {
        if create && devices == nil { setup } else { nameForm }
    }

    /// Add vault's first step, on its own so the name fits above the keyboard.
    private var setup: some View {
        GeometryReader { g in
            ScrollView {
                VStack(spacing: 24) {
                    Guide(title: tr("Choose your setup"), hint: nil)
                    SetupChoice(watch: model.platform.watch?.hasWatch == true) { devices = $0 }
                    Quiet(tr("Cancel")) { model.done() }
                }
                .padding(24)
                .frame(maxWidth: .infinity, minHeight: g.size.height)
            }
        }
    }

    private var nameForm: some View {
        VStack(spacing: 24) {
            VStack(spacing: 14) {
                // Add vault has more to fit above the keyboard: its setup's pictures, no badge.
                if !create { Badge(systemImage: "lock.fill") }
                Guide(title: create ? tr("Add vault") : tr("Unlock vault"), hint: nil)
                if let devices { SetupPictures(devices: devices) }
            }
            VStack(spacing: 14) {
                CapsuleField(icon: "key", prompt: tr("Vault name"), text: $name, focused: $focused, secure: true)
                    .onSubmit { if create { focusedAgain = true } else { submit() } }
                if create {
                    CapsuleField(icon: "key", prompt: tr("Vault name again"), text: $again, focused: $focusedAgain, secure: true)
                        .onSubmit(submit)
                    // One line under the fields: the slip if there is one, else the warning.
                    if VaultNames.differ(name, again) { Hint(tr("Names don't match")).frame(minHeight: 22) } else { NameWarning() }
                }
            }
            .frame(maxWidth: 400)
            VStack(spacing: 8) {
                Primary(create ? tr("Create vault") : tr("Unlock"), action: submit)
                    .disabled(!valid)
                if create { Quiet(tr("Back")) { again = ""; devices = nil } } else { Quiet(tr("Cancel")) { model.done() } }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onAppear { focused = true }
    }

    private var valid: Bool { VaultNames.valid(name) && (!create || VaultNames.same(name, again)) }

    private func submit() {
        guard valid else { return }
        model.submitVaultName(name, create: create, devices: devices ?? 3)
    }
}

/// Locked home: Get and Add (with a main vault), Unlock.
/// In place of the locked home while slots from before homes wait at the
/// root, unread (the device was locked when Vulti moved its files): no
/// Add vault, Scan, Unlock or Get, since this device may hold a vault.
struct StorageUnread: View {
    @ObservedObject var model: AppModel
    @Environment(\.scenePhase) private var phase

    var body: some View {
        VStack(spacing: 20) {
            Brand().padding(.top, 28)
            Spacer(minLength: 0)
            Text(say(Homes.unreadMessage))
                .font(.headline).foregroundStyle(Palette.onSurface)
                .multilineTextAlignment(.center)
                .frame(maxWidth: 360)
                .accessibilityIdentifier("storageUnread")
            Button(tr("Try again")) { model.retryStorage() }.buttonStyle(WordStyle())
            if model.canSetStorageAside {
                // The move ran and left files whose names the home already has: nothing more will move.
                Text(tr("Some files from an earlier version are still beside the vault and could not be read in. You can set them aside: they stay on this device and nothing is deleted."))
                    .font(.footnote).foregroundStyle(Palette.onSurfaceVariant)
                    .multilineTextAlignment(.center).frame(maxWidth: 360)
                Button(tr("Set aside and continue")) { model.setStorageAside() }
                    .buttonStyle(WordStyle()).accessibilityIdentifier("storageSetAside")
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 16)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onChange(of: phase) { _, p in if p == .active { model.retryStorage() } }
    }
}

struct LockedHome: View {
    @ObservedObject var model: AppModel
    @State private var site = ""
    @State private var result: GetOutcome?
    @State private var asked = ""
    @State private var busy = false
    /// The search field has focus: on a phone the unlock buttons step aside
    /// until a tap elsewhere.
    @FocusState private var searching: Bool
    @Environment(\.scenePhase) private var phase
    /// Got it on the unlocking help: its (?) is gone, and so is the line beside it.
    @AppStorage(HelpDone.key(.unlocking)) private var unlockHelpDone = false
    /// The kind picked on +, other than Login and File: its form is up.
    @State private var addingItem: ItemToAdd?
    /// A shared note's Edit from Get (SPEC.md 6.11): its form is up.
    @State private var editingNote: FoundLogin?
    /// + File: the file picker is up; the picked file opens the locked file form.
    @State private var pickingFile = false
    /// When Get was last held (a decoy Get): the tap its release makes is not a Get too.
    @State private var heldAt: Date?
    /// Counts holds of Get, for the tick under the finger.
    @State private var holds = 0
    /// "Remove this vault" was pressed: its question is up.
    @State private var removingUnopened = false

    var body: some View {
        VStack(spacing: 20) {
            // What Vulti is, near the top while Get isn't in use.
            if !usingGet {
                HomeLogos(model: model).padding(.top, 28)
                    .transition(.opacity.combined(with: .move(edge: .top)).combined(with: .scale(scale: 0.96)))
                // A vault a join saved here that was never opened here: the way out when its join did not end.
                if model.canRemoveUnopened {
                    Button(tr("Remove this vault")) { removingUnopened = true }
                        .buttonStyle(WordStyle()).accessibilityIdentifier("removeUnopened")
                        .alert(tr("Remove this vault from this device? It was never opened here."), isPresented: $removingUnopened) {
                            Button(tr("Remove"), role: .destructive) { model.removeUnopened() }
                            Button(tr("Cancel"), role: .cancel) {}
                        }
                }
            }
            Spacer(minLength: 0)
            if model.canGet {
            VStack(spacing: 12) {
                // Saves made while locked that have not joined the vault yet (a tap lists them), else "Synced <time>".
                if !usingGet { UnsyncedLabel(model: model) }
                // Get is what the home screen is for: the biggest field and the filled button.
                HStack(alignment: .top, spacing: 10) {
                    CapsuleField(icon: "magnifyingglass", prompt: tr("Site, App or File"), text: $site, focused: $searching)
                        #if os(iOS)
                        .keyboardType(.URL)
                        .submitLabel(.search)
                        #endif
                        .onSubmit { get() }
                    VStack(spacing: 10) {
                        Button(action: getTapped) {
                            // A spinner in place of the word while the Get runs.
                            ZStack {
                                Text(tr("Get")).opacity(busy ? 0 : 1)
                                if busy {
                                    ProgressView().progressViewStyle(.circular).tint(Palette.onPrimary)
                                        #if os(macOS)
                                        .controlSize(.small)
                                        #endif
                                }
                            }
                        }
                            .buttonStyle(GetStyle())
                            // Held: a Get of what the decoy vault shows (docs/APP-UI.md "Locked home").
                            .simultaneousGesture(LongPressGesture(minimumDuration: 0.5).onEnded { _ in getHeld() })
                            #if os(iOS)
                            .sensoryFeedback(.impact(weight: .medium), trigger: holds)
                            #endif
                            .accessibilityLabel(busy ? tr("Getting") : tr("Get"))
                            // Greyed while this site's result is showing: it has already been got.
                            .disabled(site.trimmingCharacters(in: .whitespaces).isEmpty || busy || result != nil)
                        // Add while locked; gone while searching.
                        if !hidePlus {
                            // Every kind, the likeliest first, each saved here while locked into the vault's inbox: no unlock.
                            Menu {
                                Button(tr("Login"), systemImage: "person.badge.key") { openAdd(site: "") }
                                // An item or a file needs this device's own vault (not only logins shared with it).
                                if model.hasVault {
                                    ItemAddButtons(only: ["note", "card"]) { k, preset in addingItem = ItemToAdd(kind: k, preset: preset) }
                                    Button(tr("File"), systemImage: "doc") { pickingFile = true }
                                    ItemAddButtons(except: ["note", "card"]) { k, preset in addingItem = ItemToAdd(kind: k, preset: preset) }
                                }
                            } label: { Image(systemName: "plus") }
                                .menuStyle(.button)
                                .menuIndicator(.hidden)
                                .buttonStyle(PlusStyle())
                                .accessibilityLabel(tr("Add"))
                                .transition(.opacity)
                        }
                    }
                    // Kept in place (so the field doesn't widen), faded while Get is in use.
                    HelpButton(topic: .whileLocked).frame(height: 60)
                        .opacity(usingGet ? 0 : 1)
                        .allowsHitTesting(!usingGet)
                        .accessibilityHidden(usingGet)
                }
                .frame(maxWidth: 480)
                if let result {
                    switch result {
                    case .found(let creds):
                        // However many logins Get finds, they scroll under the field.
                        ScrollView {
                        VStack(spacing: 12) {
                            // One login: its card. Several: their usernames, each opening its card.
                            FoundLogins(model: model, logins: creds, unlock: { model.askUnlock() },
                                        edit: { openEdit($0) }, copied: { model.copiedLocked($0) })
                                .id(creds)
                                .environment(\.oneDeviceMain, model.mainOneDevice)
                                .environment(\.codeOwner, model.membership?.from ?? "")
                                .environment(\.codeMark, model.membership?.mark)
                            // Only shared logins here: who shared them, and Leave, under what Get found.
                            if let m = sharedOnly { LeaveSharing(model: model, from: m.from).padding(.top, 4) }
                        }
                        .frame(maxWidth: 480)
                        .padding(.bottom, 12)
                        }
                        .scrollBounceBehavior(.basedOnSize)
                        .scrollDismissesKeyboard(.immediately)
                        .transition(.opacity.combined(with: .offset(y: 24)).combined(with: .scale(scale: 0.97, anchor: .top)))
                    case .none:
                        // Room under the field, two quiet lines, then Add as a word (like Unlock).
                        VStack(spacing: 4) {
                            Text(tr("None found")).font(.headline).foregroundStyle(Palette.onSurface)
                            if Sites.isBareName(asked) { Hint(tr("Try the full site, e.g. {0}", Sites.fullSite(asked))) }
                            Button { openAdd(site: Sites.fullSite(asked)) } label: { Label(tr("Add"), systemImage: "plus") }
                                .buttonStyle(WordStyle())
                                .padding(.top, 12)
                            // Only shared logins here: who shared them, and Leave.
                            if let m = sharedOnly { LeaveSharing(model: model, from: m.from).padding(.top, 16) }
                        }
                        .padding(.top, 20)
                        .transition(.opacity.combined(with: .offset(y: 16)))
                    }
                }
            }
            }
            Spacer(minLength: 0)
            if !hideButtons {
            Group {
            if let notice = model.notice { Hint(notice) }
            ShareLines(model: model)
            VStack(spacing: 12) {
                // No vault: Scan (to join one), then Add vault under it, the one filled button.
                // With shared logins Get leads instead, and Add vault is a word after Scan.
                if model.isMac {
                    HStack(spacing: 12) {
                        // No vault here: nothing to unlock.
                        if showUnlock {
                            Button { model.askUnlock() } label: { Label(tr("Unlock"), systemImage: "lock.fill") }
                                .buttonStyle(WordStyle())
                        }
                        Button { model.scan() } label: { Label(tr("Scan"), systemImage: "qrcode.viewfinder") }
                            .buttonStyle(WordStyle())
                        if addVaultWord { addVault }
                    }
                    if model.noVault && !model.canGet { addVaultPrimary }
                    HStack(spacing: 4) {
                        // No vault: the buttons say it all.
                        if showUnlock && !unlockHelpDone {
                            Hint(model.mainOneDevice ? tr("Needs your key") : tr("Needs one of your other devices"))
                        }
                        HelpButton(topic: .unlocking)
                    }
                } else {
                    // A one-device vault opens with its key: Unlock leads.
                    if showUnlock && model.mainOneDevice {
                        Button { model.askUnlock() } label: { Label(tr("Unlock"), systemImage: "lock.fill") }
                            .buttonStyle(WordStyle())
                    }
                    Button { model.scan() } label: { Label(tr("Scan"), systemImage: "qrcode.viewfinder") }
                        .buttonStyle(WordStyle())
                    if showUnlock && !model.mainOneDevice {
                        Button { model.askUnlock() } label: { Label(tr("Unlock"), systemImage: "lock.fill") }
                            .buttonStyle(WordStyle())
                    }
                    if addVaultWord { addVault }
                    if model.noVault && !model.canGet { addVaultPrimary }
                    HStack(spacing: 4) {
                        if showUnlock && !unlockHelpDone {
                            Hint(model.mainOneDevice ? (model.cosigners.isEmpty ? tr("Unlock with your key") : tr("Unlock with your watch")) : tr("Scan a Vulti code, or Unlock to show one"))
                        }
                        HelpButton(topic: .unlocking)
                    }
                }
            }
            .padding(.bottom, 24)
            }
            .transition(.opacity.combined(with: .offset(y: 16)))
            }
        }
        // Get and dismiss: the logo and buttons step aside, the result rises in.
        .animation(.smooth(duration: 0.32), value: result != nil)
        // Searching: everything but the field and Get steps aside.
        .animation(.smooth(duration: 0.3), value: usingGet)
        .animation(.smooth(duration: 0.25), value: hideButtons)
        .animation(.smooth(duration: 0.25), value: model.unsyncedCount)
        .animation(.smooth(duration: 0.2), value: hidePlus)
        .padding()
        // The version and build, tiny at the foot; it steps aside with the buttons.
        .overlay(alignment: .bottom) {
            if !usingGet {
                Text(AboutSection.version).font(.caption2).foregroundStyle(Palette.onSurfaceVariant.opacity(0.7))
                    .accessibilityLabel(tr("Version {0}", AboutSection.version))
                    .padding(.bottom, 6)
                    .transition(.opacity)
            }
        }
        // The Inbox, top left: what arrived, what waits for the vault, and who is connected.
        .overlay(alignment: .topLeading) {
            if (model.hasVault || model.membership != nil) && !usingGet {
                InboxButton(model: model)
                    .foregroundStyle(Palette.onSurfaceVariant)
                    .buttonStyle(.press)
                    .padding(.top, 6)
                    .padding(.leading, 10)
                    .transition(.opacity)
            }
        }
        .sheet(item: $model.inboxList) { InboxSheet(model: model, list: $0).vultiTheme() }
        // A card, ID, Wi-Fi network, note or SSH key from +: the item form, saved into the inbox.
        .sheet(item: $addingItem) { (k: ItemToAdd) in
            ItemForm(model: model, kind: k.kind, editing: nil, locked: true, preset: k.preset).vultiTheme()
        }
        .sheet(item: $editingNote, onDismiss: { clear() }) { n in
            if let k = Items.kind("note") { ItemForm(model: model, kind: k, editing: nil, locked: true, sharedNote: n).vultiTheme() }
        }
        // + File: the picked file opens the locked file form (as a file shared in while locked).
        .fileImporter(isPresented: $pickingFile, allowedContentTypes: [.item]) { model.pickedFile($0) }
        .onAppear { model.refreshUnsynced() }
        // Another device's ask to scan opens the scanner only while nothing here is in use.
        .onChange(of: inUse, initial: true) { _, v in model.lockedHomeInUse = v }
        .onDisappear { model.lockedHomeInUse = false }
        // How Vulti works: opens by itself the first time, then from the (?) by the description.
        .helpOnce(.howItWorks)
        // A tap on empty space ends the search and brings the buttons back.
        .background(Color.clear.contentShape(Rectangle()).onTapGesture {
            searching = false
            if result != nil { clear() }
        })
        // The whole screen, so the grid below reaches every edge.
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        // The faint grid, edge to edge; it fades away while Get is in use.
        .background {
            Lattice().ignoresSafeArea()
                .opacity(usingGet ? 0 : 1)
                .animation(.smooth(duration: 0.25), value: usingGet)
        }
        .onDisappear(perform: clear)
        // Not on .inactive: the Face ID sheet makes the scene inactive.
        .onChange(of: phase) { _, p in
            if p == .background { clear() }
            // An extension may have saved while the app was away.
            if p == .active { model.refreshUnsynced() }
        }
        .onChange(of: site) { _, s in if s != asked { result = nil } }
    }

    /// Get in use: something typed, a result showing, or (phones only) the
    /// field focused; a Mac field can hold focus from launch.
    private var usingGet: Bool { !site.isEmpty || result != nil || (searching && !model.isMac) }

    /// Get, a form or the file picker in use: not at rest (`AppModel.lockedHomeInUse`).
    private var inUse: Bool { usingGet || busy || addingItem != nil || editingNote != nil || pickingFile }

    /// Whenever Get is in use: only the field, Get and what it found stay.
    private var hideButtons: Bool { usingGet }

    /// A device with no vault can host a new one (any device can host setup).
    /// Add vault as a word: only shared logins here, so Get leads and Add vault
    /// takes Unlock's place. A device that may hold a vault shows Unlock alone
    /// (an unknown name there offers to create that vault) (docs/APP-UI.md).
    private var addVaultWord: Bool { !model.hasVault && model.canGet && !showUnlock }

    /// The membership when this device's only logins are shared ones.
    private var sharedOnly: Membership? { model.hasVault ? nil : model.membership }

    /// Unlock: not with no vault here, nor with only shared logins (Add vault
    /// takes its place there).
    private var showUnlock: Bool { !model.noVault && (model.hasVault || model.membership == nil) }

    private var addVaultPrimary: some View {
        Button { model.askCreate() } label: { Label(tr("Add vault"), systemImage: "plus") }
            .buttonStyle(PrimaryStyle())
    }

    private var addVault: some View {
        Button { model.askCreate() } label: { Label(tr("Add vault"), systemImage: "plus") }
            .buttonStyle(WordStyle())
    }

    /// A tap on Get: a Get, unless it is the release of a hold.
    private func getTapped() {
        if let h = heldAt, Date().timeIntervalSince(h) < 3 { heldAt = nil; return }
        get()
    }

    /// Get held: a Get of what the decoy vault shows, so a Get someone
    /// watches answers as the decoy will once unlocked.
    private func getHeld() {
        heldAt = Date()
        holds += 1
        get(decoy: true)
    }

    private func get(decoy: Bool = false) {
        let s = site.trimmingCharacters(in: .whitespaces)
        guard !s.isEmpty, !busy else { return }
        busy = true
        model.notice = nil
        Task {
            let r = await model.get(s, decoy: decoy)
            busy = false
            asked = s
            result = r
        }
    }

    /// (+) steps aside while searching: text typed, a result showing, or
    /// (phones only) the field focused.
    private var hidePlus: Bool { usingGet }

    private func openAdd(site: String) {
        Task { _ = await model.requestAdd(AddDraft(site: site)) }
    }

    /// Locked Edit: a new username, password or notes, saved here now and
    /// held for approval at the next unlock. The shown result is stale after it, so it clears.
    private func openEdit(_ c: FoundLogin) {
        // A note someone shared with this device: the note form; Save goes to them.
        if c.item?.kind == "note" {
            editingNote = c
            return
        }
        Task {
            let d = AddDraft(site: c.site, username: c.username, password: c.password, totp: c.totp, editing: true,
                             notes: c.notes, shared: c.shared)
            if await model.requestAdd(d) { clear() }
        }
    }

    /// Found logins are cleared when leaving the screen.
    private func clear() {
        result = nil
        site = ""
        asked = ""
    }
}

/// A file found by Get on the locked screen: its name only. Opening it needs
/// a full unlock.
struct FileCard: View {
    let label: String
    let fileName: String
    let unlock: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text(label)
                .font(.headline)
                .foregroundStyle(Palette.primary)
                .padding(.horizontal, 18).padding(.top, 14).padding(.bottom, 8)
            Label(fileName, systemImage: "doc")
                .font(.body)
                .foregroundStyle(Palette.onSurface)
                .lineLimit(1)
                .padding(.horizontal, 18).padding(.bottom, 12)
            Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18)
            Button(action: unlock) {
                Label(tr("Unlock to open"), systemImage: "lock.open")
                    .font(.body.weight(.semibold))
                    .frame(maxWidth: .infinity, minHeight: 48)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.press)
            .foregroundStyle(Palette.primary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
        .contentShape(Rectangle())
        .onTapGesture {}
    }
}

/// A file someone shared with this device, found by Get (docs/APP-UI.md
/// "A shared file"): its label, file name, type and size, and Open and
/// Save… where the device's own file says "Unlock to open". While the file
/// itself has not arrived both are disabled under "Not on this device
/// yet"; the card looks again by itself until it has.
struct SharedFileCard: View {
    @ObservedObject var model: AppModel
    let label: String
    let file: FileRef
    @State private var here = false
    @State private var busy = false
    @State private var noPreview = false
    @State private var previewURL: URL?
    @State private var exported: ExportedFile?
    @State private var exporting = false

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 8) {
                Text(label).font(.headline).foregroundStyle(Palette.primary)
                DecoyLabel(text: tr("shared"), spoken: tr("Shared"), color: Palette.shared)
                Spacer()
            }
            .padding(.horizontal, 18).padding(.top, 14).padding(.bottom, 8)
            Label(file.name, systemImage: "doc")
                .font(.body)
                .foregroundStyle(Palette.onSurface)
                .lineLimit(1)
                .padding(.horizontal, 18)
            Text(EntryList.fileSummary(file))
                .font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                .padding(.horizontal, 18).padding(.top, 2).padding(.bottom, 12)
            if !here {
                Text(tr("Not on this device yet. It arrives when {0} has Vulti open", model.membership?.from ?? tr("the owner")))
                    .font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                    .padding(.horizontal, 18).padding(.bottom, 12)
            } else if noPreview {
                Text(tr("No preview. Use Save…"))
                    .font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                    .padding(.horizontal, 18).padding(.bottom, 12)
            }
            Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18)
            HStack(spacing: 0) {
                action(tr("Open"), "eye", open)
                Divider().overlay(Palette.outlineVariant).frame(height: 28)
                action(tr("Save…"), "square.and.arrow.down", save)
            }
            .disabled(!here || busy)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
        .contentShape(Rectangle())
        .onTapGesture {}
        .task(id: file.blob) {
            let files = model.memberFiles, file = self.file
            while !Task.isCancelled {
                here = await Task.detached { files.has(file) }.value
                if here { return }
                try? await Task.sleep(nanoseconds: 2_000_000_000)
            }
        }
        .quickLookPreview($previewURL)
        .onChange(of: previewURL) { _, now in
            // The preview closed: its decrypted copy goes.
            if now == nil { AppModel.clearPreviews() }
        }
        .fileExporter(isPresented: $exporting, document: exported, contentType: .data, defaultFilename: file.name) { _ in
            exported = nil
        }
    }

    private func action(_ title: String, _ symbol: String, _ run: @escaping () -> Void) -> some View {
        Button(action: run) {
            Label(title, systemImage: symbol)
                .font(.body.weight(.semibold))
                .frame(maxWidth: .infinity, minHeight: 48)
                .contentShape(Rectangle())
        }
        .buttonStyle(.press)
        .foregroundStyle(here && !busy ? Palette.primary : Palette.onSurfaceVariant)
    }

    /// Open: inside Vulti, as an unlocked vault shows a file.
    private func open() {
        busy = true
        noPreview = false
        Task {
            let url = await model.sharedPreview(file)
            busy = false
            guard let url else { here = model.hasSharedFile(file); return }
            #if os(iOS)
            // Quick Look cannot show it: no decrypted copy stays.
            guard QLPreviewController.canPreview(url as NSURL) else {
                AppModel.clearPreviews()
                noPreview = true
                return
            }
            #endif
            previewURL = url
        }
    }

    /// Save…: the system's "save as", as Export on a file's detail.
    private func save() {
        busy = true
        Task {
            if let data = await model.sharedFileData(file) {
                exported = ExportedFile(data: data)
                exporting = true
            } else {
                here = model.hasSharedFile(file)
            }
            busy = false
        }
    }
}

/// One Get result, as on Android: the site, then username and password,
/// each a small label over its value with icon buttons on the right.
/// Edit (locked) proposes a new username, password or notes; it joins the
/// vault once approved at the next unlock.
/// What a locked Get found: one login as its card; several as a list of
/// usernames (the site too when they differ, a line for a 2FA code, never
/// the code itself), each opening its card, with a way back to the list.
struct FoundLogins: View {
    let model: AppModel
    let logins: [FoundLogin]
    let unlock: () -> Void
    let edit: (FoundLogin) -> Void
    let copied: (FoundLogin) -> Void
    @State private var picked: Int?

    var body: some View {
        if let one = logins.count == 1 ? logins.first : picked.flatMap({ logins.indices.contains($0) ? logins[$0] : nil }) {
            VStack(alignment: .leading, spacing: 8) {
                if logins.count > 1 {
                    Button { withAnimation(.easeOut(duration: 0.2)) { picked = nil } } label: {
                        HStack(spacing: 4) {
                            Image(systemName: "chevron.left").font(.body.weight(.semibold))
                            Text(trn(logins.count, "{0} logins")).font(.headline)
                        }
                        .foregroundStyle(Palette.primary)
                    }
                    .buttonStyle(.press)
                }
                card(one)
            }
        } else {
            list
        }
    }

    @ViewBuilder private func card(_ c: FoundLogin) -> some View {
        if let ref = c.fileRef {
            // A file someone shared with this device: opened here, with no unlock.
            SharedFileCard(model: model, label: c.site, file: ref)
        } else if let name = c.file {
            FileCard(label: c.site, fileName: name, unlock: unlock)
        } else if let k = c.card {
            PaymentCardView(login: c, card: k)
        } else if let item = c.item {
            // A note someone shared with this device: its Edit goes to them.
            // A shared ID, Wi-Fi network or SSH key is view only.
            FoundItemView(login: c, item: item,
                          onEdit: c.shared && item.kind == "note" && !c.id.isEmpty ? { edit(c) } : nil)
        } else {
            LoginCard(login: c, onEdit: { edit(c) }, onCopy: { copied(c) })
        }
    }

    /// Recent as its own card apart from the rest (docs/APP-UI.md "Recent
    /// groups"), when Get found both.
    private var list: some View {
        let rows = Array(logins.enumerated())
        let recent = rows.filter { $0.element.recent }
        let rest = rows.filter { !$0.element.recent }
        return VStack(alignment: .leading, spacing: 8) {
            if recent.isEmpty || rest.isEmpty {
                foundCard(rows)
            } else {
                RecentMark.header.font(.subheadline).foregroundStyle(Palette.onSurfaceVariant).padding(.leading, 6)
                foundCard(recent)
                Text(tr("All")).font(.subheadline).foregroundStyle(Palette.onSurfaceVariant).padding(.leading, 6).padding(.top, 12)
                foundCard(rest)
            }
        }
    }

    private func foundCard(_ rows: [(offset: Int, element: FoundLogin)]) -> some View {
        let sites = Set(logins.map(\.site)).count > 1
        let first = rows.first?.offset
        return VStack(spacing: 0) {
            ForEach(rows, id: \.offset) { i, c in
                if i != first { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18) }
                Button {
                    withAnimation(.easeOut(duration: 0.2)) { picked = i }
                    CodePieces.shared.sendHeld(c) // its code to the other device (SPEC.md 6.23)
                } label: {
                    HStack(spacing: 12) {
                        FoundIcon(login: c)
                        VStack(alignment: .leading, spacing: 2) {
                            HStack(spacing: 6) {
                                Text(c.card != nil || c.item != nil ? c.site : c.file ?? (c.username.isEmpty ? (c.totp != nil && c.password.isEmpty ? tr("2FA code") : tr("(no username)")) : c.username))
                                    .font(.body.weight(.semibold)).foregroundStyle(Palette.onSurface)
                                    .lineLimit(1).truncationMode(.middle)
                                if c.recent { RecentMark() }
                                if c.shared { DecoyLabel(text: tr("shared"), spoken: tr("Shared"), color: Palette.shared) }
                            }
                            if let item = c.item {
                                Text(Items.kind(item.kind)?.name ?? tr("Item")).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                            } else if let k = c.card {
                                Text(tr("Card ending {0}", String(k.number.filter(\.isNumber).suffix(4)))).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                            } else if sites { Text(c.site).font(.caption).foregroundStyle(Palette.onSurfaceVariant) }
                            // A 2FA code is never shown in the list; one held in pieces is on the other device
                            // (one device: the other piece is the key, as on the login's page).
                            if let totp = c.totp {
                                Text(totp.fixed ? (model.mainOneDevice ? tr("CVV: open the vault with your key") : tr("CVV on your other device"))
                                     : totp.piece != 0 ? (model.mainOneDevice ? tr("2FA code: open the vault with your key") : tr("2FA code on your other device"))
                                     : tr("Has a 2FA code"))
                                    .font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                            }
                            if c.ownerCode {
                                Text(tr("Needs a 2FA code from the owner")).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                            }
                        }
                        Spacer(minLength: 0)
                        Image(systemName: "chevron.right").font(.caption.weight(.semibold)).foregroundStyle(.tertiary)
                    }
                    .padding(.horizontal, 18).padding(.vertical, 14)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.press)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
    }
}

/// A payment card a locked Get found (SPEC.md 6.24): its title, then holder,
/// number (masked, with reveal) and expiry with Copy, and its CVV, which
/// shows on another device of the vault.
struct PaymentCardView: View {
    let login: FoundLogin
    let card: FoundCard
    @State private var reveal = false

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 8) {
                Image(systemName: "creditcard").foregroundStyle(Palette.primary)
                Text(login.site).font(.headline).foregroundStyle(Palette.primary)
                if login.recent { RecentMark() }
                if login.shared { DecoyLabel(text: tr("shared"), spoken: tr("Shared"), color: Palette.shared) }
                Spacer()
            }
            .padding(.horizontal, 18).padding(.top, 14).padding(.bottom, 2)
            if !card.holder.isEmpty {
                row(tr("Cardholder"), card.holder) { copy(card.holder, secret: false, label: tr("Copy cardholder")) }
                divider
            }
            row(tr("Number"), reveal ? spacedCardNumber(card.number) : "•••• " + String(card.number.filter(\.isNumber).suffix(4)), mono: !reveal) {
                Button { reveal.toggle() } label: { icon(reveal ? "eye.slash" : "eye") }
                    .buttonStyle(.press)
                    .accessibilityLabel(reveal ? tr("Hide") : tr("Reveal"))
                copy(card.number, secret: true, label: tr("Copy number"))
            }
            if !card.expiry.isEmpty {
                divider
                row(tr("Expiry"), card.expiry) { copy(card.expiry, secret: false, label: tr("Copy expiry")) }
            }
            if let cvv = login.totp {
                divider
                TotpCardRow(totp: cvv)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
        .contentShape(Rectangle())
        .onTapGesture {}
    }

    private var divider: some View { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18) }

    private func row<Buttons: View>(_ label: String, _ value: String, mono: Bool = false,
                                    @ViewBuilder buttons: () -> Buttons) -> some View {
        HStack(spacing: 18) {
            VStack(alignment: .leading, spacing: 2) {
                Text(label).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                Text(value).font(mono ? .body.monospaced() : .body).foregroundStyle(Palette.onSurface)
                    .lineLimit(1).truncationMode(.middle)
            }
            Spacer(minLength: 0)
            buttons()
        }
        .padding(.horizontal, 18).padding(.vertical, 12)
    }

    private func icon(_ name: String) -> some View {
        Image(systemName: name).font(.title3).foregroundStyle(Palette.onSurfaceVariant)
            .frame(width: 32, height: 32).contentShape(Rectangle())
    }

    private func copy(_ value: String, secret: Bool, label: String) -> some View {
        Button { Clipboard.copy(value, secret: secret) } label: { icon("doc.on.doc") }
            .buttonStyle(.press)
            .accessibilityLabel(label)
    }
}

/// An ID, Wi-Fi network, secure note or SSH key a locked Get found
/// (SPEC.md 6.25): its title, then the fields the quick store keeps, in the
/// form's order, secret ones masked with reveal, each with Copy. A note
/// shows its text. An SSH key shows its public key; the private key needs
/// an unlock.
/// A sheet for a shared note's Edit is keyed by the note's id.
extension FoundLogin: Identifiable {}

struct FoundItemView: View {
    let login: FoundLogin
    let item: FoundItem
    /// A shared note's Edit (SPEC.md 6.11); nil: no Edit.
    var onEdit: (() -> Void)? = nil
    @State private var revealed: Set<String> = []
    /// Wi-Fi: Show QR, Join and its result, as on the network's detail.
    @State private var showQR = false
    @State private var joining = false
    @State private var joinNote: String?

    /// A Wi-Fi network as an item, for its join code.
    private var wifi: Item? {
        item.kind == "wifi" ? Item(kind: "wifi", title: login.site, fields: item.fields) : nil
    }

    #if os(iOS)
    /// Join: iOS joins the network and remembers it (iOS asks first).
    private func join() {
        joining = true
        joinNote = nil
        Task {
            let note = await WifiJoin.join(ssid: item.fields["ssid"] ?? "", password: item.fields["password"] ?? "")
            joining = false
            joinNote = note
        }
    }
    #endif

    private var rows: [(key: String, label: String, value: String, secret: Bool)] {
        (Items.kind(item.kind)?.fields ?? []).compactMap { f in
            guard let v = item.fields[f.key], !v.isEmpty else { return nil }
            return (f.key, say(f.label), v, f.secret)
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 8) {
                Image(systemName: ItemLook.symbol(item.kind)).foregroundStyle(Palette.primary)
                Text(login.site).font(.headline).foregroundStyle(Palette.primary)
                if login.recent { RecentMark() }
                if login.shared { DecoyLabel(text: tr("shared"), spoken: tr("Shared"), color: Palette.shared) }
                Spacer()
                if let onEdit { Button(tr("Edit"), action: onEdit).vultiAction() }
            }
            .padding(.horizontal, 18).padding(.top, 14).padding(.bottom, 2)
            ForEach(Array(rows.enumerated()), id: \.offset) { i, r in
                if i > 0 { divider }
                let shown = !r.secret || revealed.contains(r.key)
                row(r.label, shown ? r.value : String(repeating: "•", count: 8)) {
                    if r.secret {
                        Button { if revealed.contains(r.key) { revealed.remove(r.key) } else { revealed.insert(r.key) } } label: {
                            icon(shown ? "eye.slash" : "eye")
                        }
                        .buttonStyle(.press)
                        .accessibilityLabel(shown ? tr("Hide") : tr("Reveal"))
                    }
                    copy(r.value, secret: r.secret, label: tr("Copy {0}", Words.inline(r.label)))
                }
            }
            if !login.notes.isEmpty {
                if !rows.isEmpty { divider }
                row(item.kind == "note" ? tr("Note") : tr("Notes"), login.notes, lines: 6) {
                    copy(login.notes, secret: false, label: tr("Copy note"))
                }
            }
            if item.kind == "ssh" {
                if !rows.isEmpty { divider }
                row(tr("Private key"), tr("Unlock to see it")) { EmptyView() }
            }
            if let wifi, wifiQr(item: wifi) != nil {
                if !rows.isEmpty { divider }
                HStack(spacing: 20) {
                    #if os(iOS)
                    if !(item.fields["ssid"] ?? "").isEmpty {
                        Button(action: join) {
                            HStack(spacing: 6) {
                                Label(tr("Join"), systemImage: "wifi")
                                if joining { ProgressView() }
                            }
                        }
                        .disabled(joining)
                        .vultiLink()
                    }
                    #endif
                    Button { showQR = true } label: { Label(tr("Show QR"), systemImage: "qrcode") }.vultiLink()
                    Spacer(minLength: 0)
                }
                .padding(.horizontal, 18).padding(.top, 12).padding(.bottom, joinNote == nil ? 12 : 4)
                if let joinNote {
                    Text(joinNote).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                        .padding(.horizontal, 18).padding(.bottom, 12)
                }
            }
        }
        .sheet(isPresented: $showQR) { if let wifi { WifiQRSheet(item: wifi).vultiTheme() } }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
        .contentShape(Rectangle())
        .onTapGesture {}
    }

    private var divider: some View { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18) }

    private func row<Buttons: View>(_ label: String, _ value: String, lines: Int = 1,
                                    @ViewBuilder buttons: () -> Buttons) -> some View {
        HStack(spacing: 18) {
            VStack(alignment: .leading, spacing: 2) {
                Text(label).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                Text(value).font(.body).foregroundStyle(Palette.onSurface)
                    .lineLimit(lines).truncationMode(.middle)
            }
            Spacer(minLength: 0)
            buttons()
        }
        .padding(.horizontal, 18).padding(.vertical, 12)
    }

    private func icon(_ name: String) -> some View {
        Image(systemName: name).font(.title3).foregroundStyle(Palette.onSurfaceVariant)
            .frame(width: 32, height: 32).contentShape(Rectangle())
    }

    private func copy(_ value: String, secret: Bool, label: String) -> some View {
        Button { Clipboard.copy(value, secret: secret) } label: { icon("doc.on.doc") }
            .buttonStyle(.press)
            .accessibilityLabel(label)
    }
}

struct LoginCard: View {
    let login: FoundLogin
    var onEdit: (() -> Void)?
    /// After any Copy (username, password, code): noted for Recent.
    var onCopy: (() -> Void)?
    @State private var reveal = false

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            // A standalone code has no username/password; show only the code.
            let standalone = login.username.isEmpty && login.password.isEmpty && login.totp != nil
            HStack {
                Text(login.site)
                    .font(.headline)
                    .foregroundStyle(Palette.primary)
                if login.recent { RecentMark() }
                // From the logins someone shared: an Edit goes to them.
                if login.shared { DecoyLabel(text: tr("shared"), spoken: tr("Shared"), color: Palette.shared) }
                Spacer()
                if let onEdit, !standalone {
                    Button(tr("Edit"), action: onEdit)
                        .buttonStyle(.press)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(Palette.primary)
                }
            }
            .padding(.horizontal, 18).padding(.top, 14).padding(.bottom, 2)
            if !standalone {
                row(tr("Username"), login.username) {
                    copy(login.username, secret: false, label: tr("Copy username"))
                }
                Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18)
                row(tr("Password"), reveal ? login.password : String(repeating: "•", count: 10), mono: !reveal) {
                    // Showing the password counts as a use, as a copy does.
                    Button { if !reveal { onCopy?() }; reveal.toggle() } label: { icon(reveal ? "eye.slash" : "eye") }
                        .buttonStyle(.press)
                        .accessibilityLabel(reveal ? tr("Hide") : tr("Reveal"))
                    copy(login.password, secret: true, label: tr("Copy password"))
                }
                if !login.notes.isEmpty {
                    Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18)
                    row(tr("Notes"), login.notes) {
                        copy(login.notes, secret: false, label: tr("Copy notes"))
                    }
                }
            }
            if let totp = login.totp {
                if !standalone { Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18) }
                TotpCardRow(totp: totp, onCopy: onCopy)
            }
            // Shared with this device: the login needs a code only its owner has.
            if login.ownerCode {
                Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18)
                OwnerCodeRow(login: login, onCopy: onCopy)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
        // Taps on a card stay on the card.
        .contentShape(Rectangle())
        .onTapGesture {}
    }

    private func row<Buttons: View>(_ label: String, _ value: String, mono: Bool = false,
                                    @ViewBuilder buttons: () -> Buttons) -> some View {
        HStack(spacing: 18) {
            VStack(alignment: .leading, spacing: 2) {
                Text(label).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                Text(value)
                    .font(mono ? .body.monospaced() : .body)
                    .foregroundStyle(Palette.onSurface)
                    .lineLimit(1)
                    .truncationMode(.middle)
                    .textSelection(.enabled)
            }
            Spacer(minLength: 0)
            buttons()
        }
        .padding(.horizontal, 18).padding(.vertical, 12)
    }

    private func icon(_ name: String) -> some View {
        Image(systemName: name)
            .font(.title3)
            .foregroundStyle(Palette.onSurfaceVariant)
            .frame(width: 32, height: 32)
            .contentShape(Rectangle())
    }

    private func copy(_ value: String, secret: Bool, label: String) -> some View {
        Button { Clipboard.copy(value, secret: secret); onCopy?() } label: { icon("doc.on.doc") }
            .buttonStyle(.press)
            .disabled(value.isEmpty)
            .accessibilityLabel(label)
    }
}

/// The live one-time code inside a locked-home Get result: grouped digits, a
/// countdown ring and a copy button, styled to match `LoginCard`'s rows.
/// "site · username · 2FA": Show code (one user check) joins this device's
/// piece of the code with the one the other device sent after its Get.
/// With a code field waiting there: Share (fills it and closes) and Show code.
struct CodeAskSheet: View {
    @ObservedObject var model: AppModel
    let ask: AppModel.CodeAsk

    var body: some View {
        // The sheet wears its vault's colour, whatever is in front.
        let colour = model.colour(ofAsk: ask.mark), t = Palette.tones(colour)
        // Centred, with room: the site and who, the code (or Show code), Done.
        VStack(spacing: 28) {
            VStack(spacing: 6) {
                AskFirstLine(model: model, colour: colour) {
                    Text(ask.host).font(.title2.weight(.semibold)).foregroundStyle(t.primary)
                }
                Text("\(ask.username.isEmpty ? "—" : ask.username) · \(ask.theirs.fixed ? "CVV" : "2FA")")
                    .font(.headline).foregroundStyle(t.onSurfaceVariant)
            }
            .multilineTextAlignment(.center)
            VStack(spacing: 14) {
                let cur = model.codeAsk?.id == ask.id ? model.codeAsk : nil
                if let code = cur?.code {
                    TotpCardRow(totp: code, large: true)
                        .background(t.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 20))
                } else if cur?.failed == true {
                    Text(ask.theirs.fixed ? tr("No CVV here for this card. It comes after this device's next unlock.")
                         : tr("No code here for this login. It comes after this device's next unlock."))
                        .font(.callout).foregroundStyle(t.onSurfaceVariant)
                        .multilineTextAlignment(.center)
                }
                if ask.back, cur?.failed != true {
                    // A code field waits on the other device: Share fills it there and closes;
                    // Show code is only for reading it here. Closing declines.
                    Button { Task { await model.shareCode() } } label: { Text(tr("Share")).frame(maxWidth: .infinity) }
                        .buttonStyle(.borderedProminent)
                        .controlSize(.large)
                        .keyboardShortcut(.defaultAction)
                    if cur?.code == nil {
                        Button(ask.theirs.fixed ? tr("Show CVV") : tr("Show code")) { Task { await model.showCode() } }
                            .controlSize(.large)
                            .frame(maxWidth: .infinity)
                    }
                    #if os(macOS)
                    Button("") { model.closeCodeAsk() }.keyboardShortcut(.cancelAction).hidden().frame(height: 0)
                    #endif
                } else if cur?.code == nil && cur?.failed != true {
                    Button { Task { await model.showCode() } } label: {
                        Text(ask.theirs.fixed ? tr("Show CVV") : tr("Show code")).frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                    Button(tr("Done")) { model.closeCodeAsk() }
                        .controlSize(.large)
                        .frame(maxWidth: .infinity)
                } else {
                    Button(tr("Done")) { model.closeCodeAsk() }
                        .controlSize(.large)
                        .frame(maxWidth: .infinity)
                }
            }
        }
        .padding(.horizontal, 32)
        .padding(.top, 36)
        .padding(.bottom, 28)
        #if os(macOS)
        .frame(width: 400)
        #else
        .presentationDetents([.medium])
        #endif
    }
}

/// Another of the vault's devices asks this one to sign with an SSH key
/// (docs/APP-UI.md "SSH agent"): what it is for, then Sign once, Allow for
/// 15 minutes or Decline. Each of the first two takes one user check.
struct SshAskSheet: View {
    @ObservedObject var model: AppModel
    let ask: SshAsks.Incoming

    private var line: String {
        switch ask.request {
        case .login(let user, _): return tr("Sign in as {0}", user)
        case .signature: return ask.whatLine
        }
    }

    var body: some View {
        // The colour of the vault the key is in.
        let colour = model.colour(ofHome: ask.home), t = Palette.tones(colour)
        VStack(spacing: 28) {
            VStack(spacing: 6) {
                AskFirstLine(model: model, colour: colour) {
                    Text(line).font(.title2.weight(.semibold)).foregroundStyle(t.primary)
                }
                Text(tr("SSH key “{0}”", ask.key.name)).font(.headline).foregroundStyle(t.onSurfaceVariant)
                Text(tr("Asked by {0} on {1}", say(ask.program), DeviceNames.display(ask.device))).font(.callout).foregroundStyle(t.onSurfaceVariant)
                if case .login(_, let host?) = ask.request {
                    Text(tr("Server key {0}", sshFingerprint(blob: host)))
                        .font(.caption.monospaced()).foregroundStyle(t.onSurfaceVariant)
                }
            }
            .multilineTextAlignment(.center)
            VStack(spacing: 14) {
                Button { model.answerSsh(.once) } label: { Text(tr("Sign once")).frame(maxWidth: .infinity) }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                Button { model.answerSsh(.allow) } label: { Text(tr("Allow for 15 minutes")).frame(maxWidth: .infinity) }
                    .controlSize(.large)
                Button(tr("Decline"), role: .cancel) { model.answerSsh(.decline) }
                    .controlSize(.large)
                    .frame(maxWidth: .infinity)
            }
        }
        .padding(.horizontal, 32)
        .padding(.top, 36)
        .padding(.bottom, 28)
        #if os(macOS)
        .frame(width: 400)
        #else
        .presentationDetents([.medium])
        #endif
    }
}

/// While "Allow for 15 minutes" is in force: over the home, locked or not.
struct SshAllowanceBanner: View {
    let allowance: SshAsks.Allowance

    var body: some View {
        HStack(spacing: 10) {
            Label(tr("{0} may sign with “{1}” until {2}.", allowance.device, allowance.keyName, allowance.until.formatted(date: .omitted, time: .shortened)),
                  systemImage: "key.horizontal")
                .foregroundStyle(Palette.review)
            Spacer(minLength: 8)
            Button(tr("End")) { SshAsks.shared.endAllowances(allowance.id) }
        }
    }
}

extension EnvironmentValues {
    /// The locked home's main vault is a one-device vault (SPEC.md 6.27).
    @Entry var oneDeviceMain = false
    /// A member: who shared its logins ("Asking <owner>'s devices").
    @Entry var codeOwner = ""
    /// The mark of the vault the shared logins shown are of (the membership of the home in front).
    @Entry var codeMark: String? = nil
}

/// A member's shared login whose code the owner keeps (SPEC.md 6.30):
/// "Needed. Only the owner has it" with Ask for code; then the ask's state,
/// and the code it got, in memory only, until it runs out.
struct OwnerCodeRow: View {
    let login: FoundLogin
    var onCopy: (() -> Void)?
    @Environment(\.codeOwner) private var owner
    @Environment(\.codeMark) private var vault
    @State private var askId: String?

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { ctx in
            let status = askId.flatMap { CodeAsks.shared.status($0, now: ctx.date) }
            let who = owner.isEmpty ? tr("the owner") : owner
            HStack(spacing: 18) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(tr("One-time code")).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                    switch status?.state {
                    case .asking?:
                        HStack(spacing: 8) {
                            ProgressView().controlSize(.small)
                            Text(tr("Asking {0}'s devices. Open Vulti on one of them.", who)).font(.body).foregroundStyle(Palette.onSurface)
                        }
                    case .given?:
                        Text(status?.code ?? "").font(.title.monospacedDigit().weight(.semibold)).foregroundStyle(Palette.onSurface)
                        Text(tr("{0} s left", status?.remaining ?? 0)).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                        if let next = status?.next {
                            // Sent with the code: the one after it, for when this one runs out before it is typed.
                            Text(tr("Next: {0}", next)).font(.callout.monospacedDigit()).foregroundStyle(Palette.onSurfaceVariant)
                                .textSelection(.enabled)
                        }
                    case .declined?:
                        Text(owner.isEmpty ? tr("The owner declined.") : tr("{0} declined.", owner)).font(.body).foregroundStyle(Palette.onSurface)
                    case .noAnswer?:
                        Text(tr("No answer. Ask {0} to open Vulti, then try again.", who)).font(.body).foregroundStyle(Palette.onSurface)
                    case .expired?:
                        Text(tr("Expired.")).font(.body).foregroundStyle(Palette.onSurface)
                    case nil:
                        Text(tr("Needed. Only the owner has it")).font(.body).foregroundStyle(Palette.onSurface)
                    }
                }
                Spacer(minLength: 0)
                if status?.state == .given, let code = status?.code {
                    Button { Clipboard.copy(code, secret: true); onCopy?() } label: {
                        Image(systemName: "doc.on.doc").font(.title3).foregroundStyle(Palette.onSurfaceVariant)
                            .frame(width: 32, height: 32).contentShape(Rectangle())
                    }
                    .buttonStyle(.press)
                    .accessibilityLabel(tr("Copy"))
                } else if status?.state != .asking {
                    Button(status == nil ? tr("Ask for code") : tr("Ask for code again")) {
                        askId = CodeAsks.shared.ask(host: login.site, username: login.username, mark: vault)
                    }
                    .buttonStyle(.press)
                    .font(.body.weight(.semibold))
                    .foregroundStyle(Palette.primary)
                }
            }
            .padding(.horizontal, 18).padding(.vertical, 12)
        }
        .onAppear {
            // An ask still open or answered for this login (from the browser too) shows here.
            if askId == nil { askId = CodeAsks.shared.latest(host: login.site, username: login.username, mark: vault) }
        }
    }
}

/// "<member> asks for the 2FA code" on an owner device (SPEC.md 6.30), or,
/// with another device's piece, "Share the 2FA code with <member>?". Share
/// sends it and closes; closing declines.
struct MemberAskSheet: View {
    @ObservedObject var model: AppModel
    let ask: AppModel.MemberAsk

    var body: some View {
        let cur = model.memberAsk?.id == ask.id ? model.memberAsk! : ask
        let a = cur.ask
        // The sheet wears its vault's colour, whatever is in front.
        let colour = model.colour(ofAsk: a.mark), t = Palette.tones(colour)
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                AskFirstLine(model: model, colour: colour) {
                    Text(a.theirs != nil && a.memberId.isEmpty ? tr("Share the 2FA code with {0}?", a.member)
                         : a.agent != nil ? tr("{0}'s agent asks for the 2FA code", a.member) : tr("{0} asks for the 2FA code", a.member))
                        .font(.title3.weight(.semibold)).foregroundStyle(t.onSurface)
                }
                (Text(a.host).foregroundStyle(t.primary)
                 + Text(a.username.isEmpty ? "" : " · \(a.username)").foregroundStyle(t.onSurfaceVariant))
                    .font(.callout)
            }
            switch cur.phase {
            case .otherDevice:
                Text(tr("Approve on your other device too.")).font(.callout).foregroundStyle(t.onSurface)
                Button(tr("Done")) { model.closeMemberAsk() }.frame(maxWidth: .infinity)
            case .waiting, .sending, .noCode:
                if cur.phase == .noCode {
                    Text(tr("No code here for this login.")).font(.callout).foregroundStyle(t.onSurfaceVariant)
                }
                Button { Task { await model.sendMemberCode() } } label: {
                    Text(tr("Share")).frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .keyboardShortcut(.defaultAction)
                .disabled(cur.phase == .sending)
                #if os(macOS)
                // Closing declines; on the Mac, Esc closes.
                Button("") { model.dismissMemberAsk() }.keyboardShortcut(.cancelAction).hidden().frame(height: 0)
                #endif
            }
        }
        .padding(24)
        #if os(macOS)
        .frame(width: 360)
        #else
        .presentationDetents([.medium])
        #endif
    }
}

struct TotpCardRow: View {
    let totp: Totp
    @Environment(\.oneDeviceMain) private var oneDevice
    var onCopy: (() -> Void)?
    /// The receiving device's Show code / Show CVV: the digits large.
    var large = false
    @State private var code = ""
    @State private var remaining: UInt32 = 0
    @State private var period: UInt32 = 30
    @State private var failed = false
    /// The whole code, once a co-signer gave its piece, and its name; and the one being asked.
    @State private var joined: (totp: Totp, from: String)?
    @State private var asking: String?
    /// Shown on the other device for this Get, so here too.
    @State private var given = false
    private let tick = Timer.publish(every: 1, on: .main, in: .common).autoconnect()
    private var shown: Totp { joined?.totp ?? totp }
    private var pieceOnly: Bool { shown.isPiece && !given }

    var body: some View {
        HStack(spacing: 18) {
            VStack(alignment: .leading, spacing: 2) {
                // A card's CVV (`fixed`, SPEC.md 6.24) shows the same way, as "CVV".
                Text(totp.fixed ? tr("CVV") : tr("One-time code")).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                if pieceOnly, let asking {
                    Text(tr("Asking {0}…", asking)).font(.body).foregroundStyle(Palette.onSurfaceVariant)
                } else if pieceOnly {
                    // This device's piece only: the code shows on another device of the vault.
                    // A one-device vault has no other device (SPEC.md 6.27): its key opens the vault.
                    Text(oneDevice ? tr("Open the vault with your key to see it") : tr("On your other device: open Vulti there"))
                        .font(.body).foregroundStyle(Palette.onSurfaceVariant)
                } else if failed {
                    Text(tr("Invalid code")).font(.body).foregroundStyle(Palette.error)
                } else {
                    Text(grouped(code))
                        .font(large ? .largeTitle.monospaced().weight(.medium) : .title3.monospaced().weight(.medium))
                        .monospacedDigit()
                        .foregroundStyle(Palette.onSurface)
                        .textSelection(.enabled)
                    if let from = joined?.from ?? (given ? tr("your other device") : nil) {
                        Text(tr("from {0}", from)).font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                    }
                }
            }
            Spacer(minLength: 0)
            if !failed && !pieceOnly {
                // A CVV does not roll over: no countdown.
                if !totp.fixed { CountdownRing(remaining: remaining, period: period) }
                Button { Clipboard.copy(code, secret: true); onCopy?() } label: {
                    Image(systemName: "doc.on.doc")
                        .font(.title3).foregroundStyle(Palette.onSurfaceVariant)
                        .frame(width: 32, height: 32).contentShape(Rectangle())
                }
                .buttonStyle(.press)
                .disabled(code.isEmpty)
                .accessibilityLabel(tr("Copy code"))
            }
        }
        // Large (Show code's card): room around the digits.
        .padding(.horizontal, large ? 24 : 18).padding(.vertical, large ? 20 : 12)
        .onAppear(perform: refresh)
        .onReceive(tick) { _ in refresh() }
        .task(id: totp) { await askCosigner() }
    }

    /// This device has only its piece: a co-signer that is near gives the rest, with nothing to press.
    private func askCosigner() async {
        joined = nil
        guard let c = CosignPhone.current, let name = c.canGive(totp) else { return }
        asking = name
        let got = await c.code(totp)
        asking = nil
        guard let got, !Task.isCancelled else { return }
        joined = (got.totp, got.cosigner)
        refresh()
        Haptics.success()
    }

    private func refresh() {
        if shown.isPiece {
            // Read each time: a new Get starts without it, and a code runs out.
            let there = CodePieces.shared.shownThere(totp)
            let now = there?.current()
            if let there, let now {
                code = now.code; remaining = UInt32(now.left ?? 0); period = UInt32(there.period); failed = false
            }
            if now != nil, !given { Haptics.success() }
            given = now != nil
            return
        }
        given = false
        do {
            let c = try totpCode(totp: shown, unixSeconds: UInt64(Date().timeIntervalSince1970))
            code = c.code; remaining = c.secondsRemaining; period = c.period; failed = false
        } catch {
            failed = true
        }
    }

    private func grouped(_ s: String) -> String {
        guard s.count == 6 || s.count == 8 else { return s }
        let mid = s.index(s.startIndex, offsetBy: s.count / 2)
        return "\(s[s.startIndex..<mid]) \(s[mid...])"
    }
}

/// The locked home's sharing lines (docs/APP-UI.md "On the other person's
/// device"): on a Mac account, the packages other accounts offer, with Use
/// and Not now. Shared logins once taken are not named here: Get just finds
/// them.
struct ShareLines: View {
    @ObservedObject var model: AppModel

    var body: some View {
        VStack(spacing: 12) {
            ForEach(model.shareOffers) { offer in
                VStack(spacing: 10) {
                    Text(tr("{0} shared logins with you", offer.ownerName))
                        .font(.headline)
                        .multilineTextAlignment(.center)
                    Button(tr("Use")) { model.useOffer(offer) }.buttonStyle(SecondaryStyle())
                    Button(tr("Not now")) { model.putOff(offer) }
                        .buttonStyle(.press)
                        .foregroundStyle(Palette.primary)
                }
                .padding(16)
                .frame(maxWidth: 480)
                .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 16))
            }
        }
    }
}

/// "Shared by <name>" and Leave (confirmed): in the "with me" list, and on a
/// device with no vault of its own at the foot of How Vulti works.
struct LeaveSharing: View {
    @ObservedObject var model: AppModel
    let from: String
    @State private var leaving = false

    var body: some View {
        VStack(spacing: 2) {
            HStack(spacing: 8) {
                Hint(tr("Shared by {0}", from))
                Button(tr("Leave")) { leaving = true }
                    .buttonStyle(.press)
                    .font(.callout.weight(.semibold))
                    .foregroundStyle(Palette.error)
            }
            // Automatic sync: the same line whether or not anything changed.
            if let at = model.memberUpdated {
                Hint(tr("Updated {0}", at.formatted(date: .omitted, time: .shortened)))
            }
        }
        .confirmationDialog(tr("Remove the shared logins from this device?"), isPresented: $leaving,
                            titleVisibility: .visible) {
            Button(tr("Leave"), role: .destructive) { model.leaveSharing() }
        }
    }
}


/// Over the locked home while files are dragged onto the window: where they
/// go (the vault's inbox, as a locked save) and when they join the vault.
private struct LockedDropTarget: View {
    var body: some View {
        RoundedRectangle(cornerRadius: 20)
            .fill(Palette.primaryContainer.opacity(0.92))
            .overlay(
                RoundedRectangle(cornerRadius: 20)
                    .strokeBorder(Palette.primary, style: StrokeStyle(lineWidth: 3, dash: [10, 8]))
            )
            .overlay(
                VStack(spacing: 12) {
                    Image(systemName: "tray.and.arrow.down.fill")
                        .font(.system(size: 52, weight: .semibold))
                        .foregroundStyle(Palette.primary)
                    Text(tr("Drop to save in your vault")).font(.title2.weight(.semibold))
                    Text(tr("Joins the vault at next unlock")).foregroundStyle(.secondary)
                }
                .multilineTextAlignment(.center)
            )
            .padding(16)
            .allowsHitTesting(false)
            .accessibilityElement(children: .combine)
    }
}

/// Share with a phone, on the owner's device (docs/APP-UI.md "Sharing"):
/// this device, the other phone and the link between them. Confirming: that
/// phone pulses with a "?" while its user says yes. Sending: logins flow to
/// it, with a bar of the sites it has locked to its key, as it reports them.
/// Under it three steps (scanned, their OK, sent), ticked as they pass.
struct ShareSendGraph: View {
    let send: ShareSending

    private var running: Bool { send.end == .running }
    private var tint: Color {
        switch send.end { case .done: .green; case .failed: .red; case .running: Palette.primary }
    }
    private var waiting: Bool { running && !send.receiving }

    var body: some View {
        VStack(spacing: 20) {
            HStack(spacing: 0) {
                node(Self.thisDevice, label: nil, tint: send.end == .done ? .green : Palette.primary)
                link.frame(width: 120, height: 56)
                node("iphone", label: send.name, tint: send.end == .failed ? .secondary : tint, pulse: waiting,
                     badge: send.end == .done ? "checkmark.circle.fill" : waiting ? "questionmark.circle.fill" : nil)
            }
            if send.receiving && send.total > 0 && send.end != .failed {
                VStack(spacing: 6) {
                    ProgressView(value: Double(send.done), total: Double(send.total))
                        .progressViewStyle(.linear)
                        .tint(send.end == .done ? .green : Palette.primary)
                        .frame(width: 220)
                        .animation(.easeOut(duration: 0.25), value: send.done)
                    Text("\(send.done) / \(send.total)")
                        .font(.caption.weight(.medium).monospacedDigit())
                        .foregroundStyle(.secondary)
                }
                .transition(.opacity)
            }
            steps
        }
        .animation(.smooth(duration: 0.3), value: send)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(send.receiving ? tr("Sending, {0} of {1}", send.done, send.total) : tr("Waiting for {0}", send.name))
    }

    #if os(macOS)
    private static let thisDevice = "laptopcomputer"
    #else
    private static let thisDevice = "iphone"
    #endif

    /// The line: made (the phone scanned), with logins flowing along it while sending.
    private var link: some View {
        TimelineView(.animation(paused: !(running && send.receiving))) { ctx in
            Canvas { g, size in
                let y = size.height / 2
                let a = CGPoint(x: 6, y: y), b = CGPoint(x: size.width - 6, y: y)
                var line = Path()
                line.move(to: a)
                line.addLine(to: b)
                if send.end == .failed {
                    g.stroke(line, with: .color(.red), style: StrokeStyle(lineWidth: 2, lineCap: .round, dash: [5, 6]))
                } else {
                    g.stroke(line, with: .color(tint), style: StrokeStyle(lineWidth: 3, lineCap: .round))
                }
                guard running && send.receiving else { return }
                let t = ctx.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 1.4) / 1.4
                for i in 0..<3 {
                    let f = (t + Double(i) / 3).truncatingRemainder(dividingBy: 1)
                    let x = a.x + (b.x - a.x) * f
                    g.fill(Path(ellipseIn: CGRect(x: x - 4, y: y - 4, width: 8, height: 8)), with: .color(Palette.primary))
                }
            }
        }
        .overlay {
            if send.end == .failed {
                Image(systemName: "xmark.circle.fill").font(.system(size: 26)).foregroundStyle(.red)
                    .background(Circle().fill(Palette.surface))
            }
        }
    }

    private func node(_ symbol: String, label: String?, tint: Color, pulse: Bool = false, badge: String? = nil) -> some View {
        VStack(spacing: 4) {
            ZStack(alignment: .topTrailing) {
                Circle().stroke(tint, lineWidth: 2)
                    .frame(width: 72, height: 72)
                    .overlay(Image(systemName: symbol).font(.system(size: 30)).foregroundStyle(tint))
                    .phaseAnimator(pulse ? [1.0, 1.12] : [1.0]) { v, s in v.scaleEffect(s) } animation: { _ in .easeInOut(duration: 0.7) }
                if let badge {
                    Image(systemName: badge).font(.system(size: 22))
                        .foregroundStyle(send.end == .done ? .green : Palette.primary)
                        .background(Circle().fill(Palette.surface))
                        .transition(.scale.combined(with: .opacity))
                }
            }
            Text(label ?? " ")
                .font(.caption.weight(.medium))
                .lineLimit(1).truncationMode(.tail)
                .frame(width: 96)
        }
    }

    /// Scanned, their OK, sent: ticked when past, gold now, red where it failed.
    private var steps: some View {
        let now = send.receiving ? 2 : 1
        let items = [("qrcode.viewfinder", tr("Scanned")), ("checkmark", tr("Their OK")), ("arrow.down", tr("Sent"))]
        return HStack(spacing: 0) {
            ForEach(0..<3, id: \.self) { i in
                if i > 0 {
                    Rectangle().fill(i <= now ? Palette.primary : Color.secondary.opacity(0.5)).frame(width: 28, height: 2)
                }
                let passed = i < now || send.end == .done
                let here = i == now && send.end != .done
                let c: Color = passed ? .green : here ? (send.end == .failed ? .red : Palette.primary) : .secondary.opacity(0.5)
                Circle().stroke(c, lineWidth: 2)
                    .background(Circle().fill(passed ? Color.green.opacity(0.15) : .clear))
                    .frame(width: 34, height: 34)
                    .overlay(Image(systemName: passed ? "checkmark" : here && send.end == .failed ? "xmark" : items[i].0)
                        .font(.system(size: 15, weight: .semibold)).foregroundStyle(c))
                    .accessibilityLabel(items[i].1)
            }
        }
    }
}

/// A locked Get list's row icon, as the vault's list draws them: a login's
/// username letter in a circle, an item's or a card's kind, a file.
struct FoundIcon: View {
    let login: FoundLogin

    var body: some View {
        Group {
            if login.file != nil {
                Image(systemName: "doc").font(.body)
            } else if login.card != nil {
                Image(systemName: ItemLook.symbol("card")).font(.body)
            } else if let item = login.item {
                Image(systemName: ItemLook.symbol(item.kind)).font(.body)
            } else if login.username.isEmpty, login.totp != nil, login.password.isEmpty {
                Image(systemName: "number").font(.body)
            } else {
                Text(String((login.username.isEmpty ? "?" : login.username).prefix(1)).uppercased()).font(.headline)
            }
        }
        .foregroundStyle(Palette.primary)
        .frame(width: 34, height: 34)
        .background(Palette.primary.opacity(0.14), in: Circle())
        .accessibilityHidden(true)
    }
}
