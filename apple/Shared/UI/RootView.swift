// Every screen of docs/APP-UI.md, the same code on Mac and iPhone.
import Combine
import QuickLook
import SwiftUI
import UniformTypeIdentifiers

struct RootView: View {
    @ObservedObject var model: AppModel
    /// Files are being dragged over the window.
    @State private var dropping = false

    var body: some View {
        ZStack(alignment: .topTrailing) {
            // A new screen fades through with a slight zoom; updates to the
            // same screen (a step's title, a result) do not animate here.
            content.frame(maxWidth: .infinity, maxHeight: .infinity)
                .vultiTheme()
                .id(model.screen.kind)
                .transition(.asymmetric(insertion: .opacity.combined(with: .scale(scale: 0.97)),
                                        removal: .opacity))
            // Locked: a drop is saved now, into the inbox; the window says so while files hover.
            if dropping && model.screen == .locked && model.hasMain && !model.checkingKey {
                LockedDropTarget().transition(.opacity)
            }
            if model.keyStorage == .software {
                Text("software key")
                    .font(.caption2)
                    .foregroundStyle(Palette.review)
                    .padding(8)
                    .allowsHitTesting(false)
            }
        }
        .animation(.smooth(duration: 0.3), value: model.screen.kind)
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
            SshAskSheet(model: model, ask: ask).vultiTheme()
        }
        // Another device did a Get for a login whose code needs two devices (SPEC.md 6.23).
        .sheet(item: $model.codeAsk) { ask in
            CodeAskSheet(model: model, ask: ask).vultiTheme()
        }
        // A member asks for a login's code (SPEC.md 6.30); after the 2FA ask if one is open.
        .sheet(item: Binding(get: { model.codeAsk == nil ? model.memberAsk : nil },
                             set: { if $0 == nil, model.memberAsk != nil { model.closeMemberAsk() } })) { ask in
            MemberAskSheet(model: model, ask: ask).vultiTheme()
        }
        // Passwords > Export to app (and other apps' credential exchange).
        .onContinueUserActivity("ASCredentialExchangeActivity") { a in
            if let t = CredentialExchange.token(a) { model.receiveExchange(t) }
        }
        #if os(iOS)
        // otpauth:// setup links, and files opened with Vulti (the share
        // sheet, Files); the Mac gets both in its app delegate.
        .onOpenURL { url in
            if url.isFileURL { model.receiveFiles([url]) } else { model.receiveOtpauth(url) }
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
        .alert("Error", isPresented: Binding(get: { model.error != nil }, set: { if !$0 { model.error = nil } })) {
            Button("OK") { model.error = nil }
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
                    Image(systemName: "questionmark.circle").font(.system(size: 72)).foregroundStyle(.secondary)
                    CreateVaultConfirm(name: name) { model.createVault(name, devices: $0) }
                    Button { model.scan() } label: { Label("Scan instead", systemImage: "qrcode.viewfinder") }
                        .buttonStyle(SecondaryStyle())
                    Quiet("Cancel") { model.done() }
                }
                .padding(24)
                .frame(maxWidth: .infinity)
            }
        case .setupQR(let slot, let qr):
            VStack(spacing: 24) {
                if let j = model.join { JoinSteps(join: j) }
                Guide(title: slot == 2 ? "Scan with your second device" : "Scan with your third device", hint: nil)
                QRImage(text: qr)
                Quiet("Cancel") { model.done() }
            }
            .padding(24)
        case .showQR(let title, let qr):
            VStack(spacing: 24) {
                if let j = model.join { JoinSteps(join: j) }
                Guide(title: title, hint: nil)
                QRImage(text: qr)
                Quiet("Cancel") { model.done() }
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
                Quiet("Cancel") { model.done() }
            }
            .padding(24)
        case .scanning:
            #if os(iOS)
            ZStack(alignment: .bottom) {
                QRScanner { model.scanned($0) }.ignoresSafeArea()
                VStack(spacing: 16) {
                    Text("Point at the Vulti code")
                        .font(.callout.weight(.medium))
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                    ScanPictureHint()
                    // Choose image on the left; an equal space on the right keeps Cancel centred.
                    HStack(spacing: 8) {
                        ChoosePictureButton(model: model, icon: true)
                        Button("Cancel") { model.done() }
                            .buttonStyle(SecondaryStyle(filled: true))
                        Color.clear.frame(width: 56, height: 56)
                    }
                }
                .padding(.bottom, 40)
            }
            #else
            VStack(spacing: 20) {
                Guide(title: "Hold the code up to the camera", hint: "The code on your other device. Or drop an image here, or choose one.")
                QRScanner { model.scanned($0) }
                    .frame(width: 420, height: 315)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                HStack(spacing: 12) {
                    ChoosePictureButton(model: model)
                    Button("Cancel", role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
                }
                Hint("An emergency key picture can't be scanned. Choose or drop the image instead.")
            }
            .padding(32)
            #endif
        case .keyOpen:
            // A one-device vault: the picture key opens it. The code is the
            // backup, for a lost key.
            VStack(spacing: 24) {
                Image(systemName: "key.fill").font(.system(size: 48)).foregroundStyle(Palette.primary)
                #if os(iOS)
                Guide(title: "Open with your key", hint: "Choose the picture key you saved")
                #else
                Guide(title: "Open with your key", hint: "Choose the picture key you saved, or drop it here")
                #endif
                ChoosePictureButton(model: model, label: "Choose your key")
                Button("Cancel", role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
                Quiet("Lost your key? Use your code") { model.scan() }
            }
            .padding(32)
        case .hosting(let qr):
            VStack(spacing: 24) {
                Guide(title: "Scan with your other device")
                QRImage(text: qr)
                Button("Cancel", role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
            }
            .padding(32)
        case .sharing(let qr):
            VStack(spacing: 24) {
                Guide(title: "Scan with their device", hint: "Only the first time. After that it updates on its own while both have Vulti open")
                QRImage(text: qr)
                // For a device that cannot scan (an agent on a server, docs/REMOTE-AGENT.md):
                // the same code as text, answered while this stays on screen.
                HStack(spacing: 20) {
                    Button { Clipboard.copy(qr, secret: true) } label: { Label("Copy code", systemImage: "doc.on.doc") }
                    ShareLink(item: qr) { Label("Send code…", systemImage: "square.and.arrow.up") }
                }
                .buttonStyle(.borderless)
                .foregroundStyle(Palette.primary)
                Text("Keep this open until they answer.").font(.caption).foregroundStyle(.secondary)
                Button("Cancel", role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
            }
            .padding(32)
        case .shareAsk(let name):
            VStack(spacing: 24) {
                Badge(systemImage: "person.2.fill")
                Guide(title: "Share with \(name)?")
                Primary("Share") { model.answerShare(true) }
                Button("Don't", role: .cancel) { model.answerShare(false) }.buttonStyle(SecondaryStyle())
            }
            .padding()
        case .approve(let name):
            VStack(spacing: 24) {
                ProgressView().controlSize(.large)
                Guide(title: "Unlocking with \(name)")
                Button("Cancel", role: .cancel) { model.done() }.buttonStyle(SecondaryStyle())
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
                Primary("Done") { model.done() }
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
                Primary("Done") { model.done() }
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
        case .restoreOffer:
            RestoreOfferView(model: model)
        case .checkScan:
            #if os(iOS)
            ZStack(alignment: .bottom) {
                QRScanner { model.checkScanned($0) }.ignoresSafeArea()
                VStack(spacing: 16) {
                    Text("Point at the emergency key's QR")
                        .font(.callout.weight(.medium))
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                    Button("Cancel") { model.startKeyCheck() }
                        .buttonStyle(SecondaryStyle(filled: true))
                }
                .padding(.bottom, 40)
            }
            #else
            VStack(spacing: 20) {
                Guide(title: "Hold the key's QR up to the camera", hint: "Or drop its image here.")
                QRScanner { model.checkScanned($0) }
                    .frame(width: 420, height: 315)
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                Button("Cancel", role: .cancel) { model.startKeyCheck() }.buttonStyle(SecondaryStyle())
            }
            .padding(32)
            #endif
        case .locked:
            LockedHome(model: model)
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

/// 3 devices (first, chosen), 2 devices or 1 device, with what each means
/// (docs/APP-UI.md "Adding a vault").
struct DeviceCountChoice: View {
    @Binding var devices: Int
    var body: some View {
        VStack(spacing: 10) {
            Picker("Devices", selection: $devices) {
                Text("3 devices").tag(3)
                Text("2 devices").tag(2)
                Text("1 device").tag(1)
            }
            .pickerStyle(.segmented)
            .labelsHidden()
            Text(Self.line(devices))
                .font(.callout)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
    }

    static func line(_ devices: Int) -> String {
        switch devices {
        case 1: return "Plus a QR code and a picture key. Use one each time you open the vault"
        case 2: return "Plus an emergency key, if one is lost"
        default: return "Recommended. Any two of them open the vault"
        }
    }
}

/// Under a new vault's name: it is the only way in.
struct NameWarning: View {
    var body: some View {
        Label("This name can't be recovered", systemImage: "exclamationmark.triangle.fill")
            .font(.callout.weight(.medium))
            .foregroundStyle(Palette.review)
            .frame(minHeight: 22)
    }
}

/// After Unlock found no vault: create one with the name just typed, with
/// two or three devices. The name is not shown; it is typed once more,
/// unseen, so a slip is caught.
struct CreateVaultConfirm: View {
    let name: String
    let create: (_ devices: Int) -> Void
    @State private var again = ""
    @State private var devices = 3
    @FocusState private var focused: Bool

    var body: some View {
        Guide(title: "No vault on this device", hint: "Create one with that name?")
        DeviceCountChoice(devices: $devices).frame(maxWidth: 400)
        VStack(spacing: 14) {
            CapsuleField(icon: "key", prompt: "Vault name again", text: $again, focused: $focused, secure: true)
                .onSubmit { if VaultNames.same(name, again) { create(devices) } }
            if VaultNames.differ(name, again) { Hint("Names don't match") }
        }
        .frame(maxWidth: 400)
        .onAppear { focused = true }
        NameWarning()
        Primary("Create vault") { create(devices) }.disabled(!VaultNames.same(name, again))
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
                Text(done == steps.count ? "All \(steps.count) devices joined" : "Step \(done + 1) of \(steps.count)")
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
        .accessibilityLabel("Step \(n) of \(total), \(step.title)\(step.detail.isEmpty ? "" : ", \(step.detail)")")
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
    @State private var devices = 3
    @FocusState private var focused: Bool
    @FocusState private var focusedAgain: Bool

    var body: some View {
        VStack(spacing: 24) {
            VStack(spacing: 14) {
                // Add vault has more to fit above the keyboard: its title alone.
                if !create { Badge(systemImage: "lock.fill") }
                Guide(title: create ? "Add vault" : "Unlock vault", hint: nil)
            }
            VStack(spacing: 14) {
                CapsuleField(icon: "key", prompt: "Vault name", text: $name, focused: $focused, secure: true)
                    .onSubmit { if create { focusedAgain = true } else { submit() } }
                if create {
                    CapsuleField(icon: "key", prompt: "Vault name again", text: $again, focused: $focusedAgain, secure: true)
                        .onSubmit(submit)
                    // One line under the fields: the slip if there is one, else the warning.
                    if VaultNames.differ(name, again) { Hint("Names don't match").frame(minHeight: 22) } else { NameWarning() }
                }
            }
            .frame(maxWidth: 400)
            if create { DeviceCountChoice(devices: $devices).frame(maxWidth: 400) }
            VStack(spacing: 8) {
                Primary(create ? "Create vault" : "Unlock", action: submit)
                    .disabled(!valid)
                Quiet("Cancel") { model.done() }
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onAppear { focused = true }
    }

    private var valid: Bool { VaultNames.valid(name) && (!create || VaultNames.same(name, again)) }

    private func submit() {
        guard valid else { return }
        model.submitVaultName(name, create: create, devices: devices)
    }
}

/// Locked home: Get and Add (with a main vault), Unlock.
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
    @State private var addingItem: ItemKind?
    /// A shared note's Edit from Get (SPEC.md 6.11): its form is up.
    @State private var editingNote: FoundLogin?
    /// + File: the file picker is up; the picked file opens the locked file form.
    @State private var pickingFile = false
    /// When Get was last held (a decoy Get): the tap its release makes is not a Get too.
    @State private var heldAt: Date?
    /// Counts holds of Get, for the tick under the finger.
    @State private var holds = 0

    var body: some View {
        VStack(spacing: 20) {
            // What Vulti is, near the top while Get isn't in use.
            if !usingGet {
                Brand().padding(.top, 28)
                    .transition(.opacity.combined(with: .move(edge: .top)).combined(with: .scale(scale: 0.96)))
            }
            Spacer(minLength: 0)
            if model.canGet {
            VStack(spacing: 12) {
                // Saves made while locked that have not joined the vault yet (a tap lists them), else "Synced <time>".
                if !usingGet { UnsyncedLabel(model: model) }
                // Get is what the home screen is for: the biggest field and the filled button.
                HStack(alignment: .top, spacing: 10) {
                    CapsuleField(icon: "magnifyingglass", prompt: "Site, App or File", text: $site, focused: $searching)
                        #if os(iOS)
                        .keyboardType(.URL)
                        .submitLabel(.search)
                        #endif
                        .onSubmit { get() }
                    VStack(spacing: 10) {
                        Button(action: getTapped) {
                            // A spinner in place of the word while the Get runs.
                            ZStack {
                                Text("Get").opacity(busy ? 0 : 1)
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
                            .accessibilityLabel(busy ? "Getting" : "Get")
                            // Greyed while this site's result is showing: it has already been got.
                            .disabled(site.trimmingCharacters(in: .whitespaces).isEmpty || busy || result != nil)
                        // Add while locked; gone while searching.
                        if !hidePlus {
                            // Every kind first, each saved here while locked into the vault's inbox: no unlock.
                            Menu {
                                Button("Login", systemImage: "person.badge.key") { openAdd(site: "") }
                                // An item or a file needs this device's own vault (not only logins shared with it).
                                if model.hasMain {
                                    ForEach(Items.kinds) { k in
                                        Button(k.name, systemImage: ItemLook.symbol(k.kind)) { addingItem = k }
                                    }
                                    Button("File", systemImage: "doc") { pickingFile = true }
                                }
                            } label: { Image(systemName: "plus") }
                                .menuStyle(.button)
                                .menuIndicator(.hidden)
                                .buttonStyle(PlusStyle())
                                .accessibilityLabel("Add")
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
                            Text("None found").font(.headline).foregroundStyle(Palette.onSurface)
                            if Sites.isBareName(asked) { Hint("Try the full site, e.g. \(Sites.fullSite(asked))") }
                            Button { openAdd(site: Sites.fullSite(asked)) } label: { Label("Add", systemImage: "plus") }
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
                            Button { model.askUnlock() } label: { Label("Unlock", systemImage: "lock.fill") }
                                .buttonStyle(WordStyle())
                        }
                        Button { model.scan() } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                            .buttonStyle(WordStyle())
                        if addVaultWord { addVault }
                    }
                    if model.noVault && !model.canGet { addVaultPrimary }
                    HStack(spacing: 4) {
                        // No vault: the buttons say it all.
                        if showUnlock && !unlockHelpDone {
                            Hint(model.mainOneDevice ? "Needs your key" : "Needs one of your other devices")
                        }
                        HelpButton(topic: .unlocking)
                    }
                } else {
                    // A one-device vault opens with its key: Unlock leads.
                    if showUnlock && model.mainOneDevice {
                        Button { model.askUnlock() } label: { Label("Unlock", systemImage: "lock.fill") }
                            .buttonStyle(WordStyle())
                    }
                    Button { model.scan() } label: { Label("Scan", systemImage: "qrcode.viewfinder") }
                        .buttonStyle(WordStyle())
                    if showUnlock && !model.mainOneDevice {
                        Button { model.askUnlock() } label: { Label("Unlock", systemImage: "lock.fill") }
                            .buttonStyle(WordStyle())
                    }
                    if addVaultWord { addVault }
                    if model.noVault && !model.canGet { addVaultPrimary }
                    HStack(spacing: 4) {
                        if showUnlock && !unlockHelpDone {
                            Hint(model.mainOneDevice ? "Unlock with your key" : "Scan a Vulti code, or Unlock to show one")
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
        // The Inbox, top right: what arrived, what waits for the vault, and who is connected.
        .overlay(alignment: .topTrailing) {
            if (model.hasMain || model.membership != nil) && !usingGet {
                InboxButton(model: model)
                    .foregroundStyle(Palette.onSurfaceVariant)
                    .buttonStyle(.press)
                    .padding(.top, 6)
                    .padding(.trailing, 10)
                    .transition(.opacity)
            }
        }
        .sheet(item: $model.inboxList) { InboxSheet(model: model, list: $0).vultiTheme() }
        // A card, ID, Wi-Fi network, note or SSH key from +: the item form, saved into the inbox.
        .sheet(item: $addingItem) { k in
            ItemForm(model: model, kind: k, editing: nil, locked: true).vultiTheme()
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
    private var addVaultWord: Bool { !model.hasMain && model.canGet && !showUnlock }

    /// The membership when this device's only logins are shared ones.
    private var sharedOnly: Membership? { model.hasMain ? nil : model.membership }

    /// Unlock: not with no vault here, nor with only shared logins (Add vault
    /// takes its place there).
    private var showUnlock: Bool { !model.noVault && (model.hasMain || model.membership == nil) }

    private var addVaultPrimary: some View {
        Button { model.askCreate() } label: { Label("Add vault", systemImage: "plus") }
            .buttonStyle(PrimaryStyle())
    }

    private var addVault: some View {
        Button { model.askCreate() } label: { Label("Add vault", systemImage: "plus") }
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
                Label("Unlock to open", systemImage: "lock.open")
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
                DecoyLabel(text: "shared", spoken: "Shared", color: Palette.shared)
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
                Text("Not on this device yet. It arrives when \(model.membership?.from ?? "the owner") has Vulti open")
                    .font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                    .padding(.horizontal, 18).padding(.bottom, 12)
            } else if noPreview {
                Text("No preview. Use Save…")
                    .font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                    .padding(.horizontal, 18).padding(.bottom, 12)
            }
            Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18)
            HStack(spacing: 0) {
                action("Open", "eye", open)
                Divider().overlay(Palette.outlineVariant).frame(height: 28)
                action("Save…", "square.and.arrow.down", save)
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
                            Text("\(logins.count) logins").font(.headline)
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
                Text("All").font(.subheadline).foregroundStyle(Palette.onSurfaceVariant).padding(.leading, 6).padding(.top, 12)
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
                                Text(c.card != nil || c.item != nil ? c.site : c.file ?? (c.username.isEmpty ? (c.totp != nil && c.password.isEmpty ? "2FA code" : "(no username)") : c.username))
                                    .font(.body.weight(.semibold)).foregroundStyle(Palette.onSurface)
                                    .lineLimit(1).truncationMode(.middle)
                                if c.recent { RecentMark() }
                                if c.shared { DecoyLabel(text: "shared", spoken: "Shared", color: Palette.shared) }
                            }
                            if let item = c.item {
                                Text(Items.kind(item.kind)?.name ?? "Item").font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                            } else if let k = c.card {
                                Text("Card ending \(String(k.number.filter(\.isNumber).suffix(4)))").font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                            } else if sites { Text(c.site).font(.caption).foregroundStyle(Palette.onSurfaceVariant) }
                            // A 2FA code is never shown in the list; one held in pieces is on the other device.
                            if let totp = c.totp {
                                Text(totp.fixed ? "CVV on your other device" : totp.piece != 0 ? "2FA code on your other device" : "Has a 2FA code")
                                    .font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                            }
                            if c.ownerCode {
                                Text("Needs a 2FA code from the owner").font(.caption).foregroundStyle(Palette.onSurfaceVariant)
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
                if login.shared { DecoyLabel(text: "shared", spoken: "Shared", color: Palette.shared) }
                Spacer()
            }
            .padding(.horizontal, 18).padding(.top, 14).padding(.bottom, 2)
            if !card.holder.isEmpty {
                row("Cardholder", card.holder) { copy(card.holder, secret: false, label: "Copy cardholder") }
                divider
            }
            row("Number", reveal ? spacedCardNumber(card.number) : "•••• " + String(card.number.filter(\.isNumber).suffix(4)), mono: !reveal) {
                Button { reveal.toggle() } label: { icon(reveal ? "eye.slash" : "eye") }
                    .buttonStyle(.press)
                    .accessibilityLabel(reveal ? "Hide" : "Reveal")
                copy(card.number, secret: true, label: "Copy number")
            }
            if !card.expiry.isEmpty {
                divider
                row("Expiry", card.expiry) { copy(card.expiry, secret: false, label: "Copy expiry") }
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
            return (f.key, f.label, v, f.secret)
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack(spacing: 8) {
                Image(systemName: ItemLook.symbol(item.kind)).foregroundStyle(Palette.primary)
                Text(login.site).font(.headline).foregroundStyle(Palette.primary)
                if login.recent { RecentMark() }
                if login.shared { DecoyLabel(text: "shared", spoken: "Shared", color: Palette.shared) }
                Spacer()
                if let onEdit { Button("Edit", action: onEdit).vultiAction() }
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
                        .accessibilityLabel(shown ? "Hide" : "Reveal")
                    }
                    copy(r.value, secret: r.secret, label: "Copy \(r.label.lowercased())")
                }
            }
            if !login.notes.isEmpty {
                if !rows.isEmpty { divider }
                row(item.kind == "note" ? "Note" : "Notes", login.notes, lines: 6) {
                    copy(login.notes, secret: false, label: "Copy note")
                }
            }
            if item.kind == "ssh" {
                if !rows.isEmpty { divider }
                row("Private key", "Unlock to see it") { EmptyView() }
            }
            if let wifi, wifiQr(item: wifi) != nil {
                if !rows.isEmpty { divider }
                HStack(spacing: 20) {
                    #if os(iOS)
                    if !(item.fields["ssid"] ?? "").isEmpty {
                        Button(action: join) {
                            HStack(spacing: 6) {
                                Label("Join", systemImage: "wifi")
                                if joining { ProgressView() }
                            }
                        }
                        .disabled(joining)
                        .vultiLink()
                    }
                    #endif
                    Button { showQR = true } label: { Label("Show QR", systemImage: "qrcode") }.vultiLink()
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
                if login.shared { DecoyLabel(text: "shared", spoken: "Shared", color: Palette.shared) }
                Spacer()
                if let onEdit, !standalone {
                    Button("Edit", action: onEdit)
                        .buttonStyle(.press)
                        .font(.body.weight(.semibold))
                        .foregroundStyle(Palette.primary)
                }
            }
            .padding(.horizontal, 18).padding(.top, 14).padding(.bottom, 2)
            if !standalone {
                row("Username", login.username) {
                    copy(login.username, secret: false, label: "Copy username")
                }
                Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18)
                row("Password", reveal ? login.password : String(repeating: "•", count: 10), mono: !reveal) {
                    // Showing the password counts as a use, as a copy does.
                    Button { if !reveal { onCopy?() }; reveal.toggle() } label: { icon(reveal ? "eye.slash" : "eye") }
                        .buttonStyle(.press)
                        .accessibilityLabel(reveal ? "Hide" : "Reveal")
                    copy(login.password, secret: true, label: "Copy password")
                }
                if !login.notes.isEmpty {
                    Divider().overlay(Palette.outlineVariant).padding(.horizontal, 18)
                    row("Notes", login.notes) {
                        copy(login.notes, secret: false, label: "Copy notes")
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
struct CodeAskSheet: View {
    @ObservedObject var model: AppModel
    let ask: AppModel.CodeAsk

    var body: some View {
        // Centred, with room: the site and who, the code (or Show code), Done.
        VStack(spacing: 28) {
            VStack(spacing: 6) {
                Text(ask.host).font(.title2.weight(.semibold)).foregroundStyle(Palette.primary)
                Text("\(ask.username.isEmpty ? "—" : ask.username) · \(ask.theirs.fixed ? "CVV" : "2FA")")
                    .font(.headline).foregroundStyle(Palette.onSurfaceVariant)
            }
            .multilineTextAlignment(.center)
            VStack(spacing: 14) {
                if let code = model.codeAsk?.code {
                    TotpCardRow(totp: code, large: true)
                        .background(Palette.surfaceContainerHigh, in: RoundedRectangle(cornerRadius: 20))
                } else if model.codeAsk?.failed == true {
                    Text(ask.theirs.fixed ? "No CVV here for this card. It comes after this device's next unlock."
                         : "No code here for this login. It comes after this device's next unlock.")
                        .font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                        .multilineTextAlignment(.center)
                } else {
                    Button { Task { await model.showCode() } } label: {
                        Text(ask.theirs.fixed ? "Show CVV" : "Show code").frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                }
                Button("Done") { model.codeAsk = nil }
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

/// Another of the vault's devices asks this one to sign with an SSH key
/// (docs/APP-UI.md "SSH agent"): what it is for, then Sign once, Allow for
/// 15 minutes or Decline. Each of the first two takes one user check.
struct SshAskSheet: View {
    @ObservedObject var model: AppModel
    let ask: SshAsks.Incoming

    private var line: String {
        switch ask.request {
        case .login(let user, _): return "Sign in as \(user)"
        case .signature: return ask.what.prefix(1).uppercased() + ask.what.dropFirst()
        }
    }

    var body: some View {
        VStack(spacing: 28) {
            VStack(spacing: 6) {
                Text(line).font(.title2.weight(.semibold)).foregroundStyle(Palette.primary)
                Text("SSH key “\(ask.key.name)”").font(.headline).foregroundStyle(Palette.onSurfaceVariant)
                Text("Asked by \(ask.program) on \(ask.device)").font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                if case .login(_, let host?) = ask.request {
                    Text("Server key \(sshFingerprint(blob: host))")
                        .font(.caption.monospaced()).foregroundStyle(Palette.onSurfaceVariant)
                }
            }
            .multilineTextAlignment(.center)
            VStack(spacing: 14) {
                Button { model.answerSsh(.once) } label: { Text("Sign once").frame(maxWidth: .infinity) }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                Button { model.answerSsh(.allow) } label: { Text("Allow for 15 minutes").frame(maxWidth: .infinity) }
                    .controlSize(.large)
                Button("Decline", role: .cancel) { model.answerSsh(.decline) }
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
            Label("\(allowance.device) may sign with “\(allowance.keyName)” until \(allowance.until.formatted(date: .omitted, time: .shortened)).",
                  systemImage: "key.horizontal")
                .foregroundStyle(Palette.review)
            Spacer(minLength: 8)
            Button("End") { SshAsks.shared.endAllowances(allowance.id) }
        }
    }
}

extension EnvironmentValues {
    /// The locked home's main vault is a one-device vault (SPEC.md 6.27).
    @Entry var oneDeviceMain = false
    /// A member: who shared its logins ("Asking <owner>'s devices").
    @Entry var codeOwner = ""
}

/// A member's shared login whose code the owner keeps (SPEC.md 6.30):
/// "Needed. Only the owner has it" with Ask for code; then the ask's state,
/// and the code it got, in memory only, until it runs out.
struct OwnerCodeRow: View {
    let login: FoundLogin
    var onCopy: (() -> Void)?
    @Environment(\.codeOwner) private var owner
    @State private var askId: String?

    var body: some View {
        TimelineView(.periodic(from: .now, by: 1)) { ctx in
            let status = askId.flatMap { CodeAsks.shared.status($0, now: ctx.date) }
            let who = owner.isEmpty ? "the owner" : owner
            HStack(spacing: 18) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("One-time code").font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                    switch status?.state {
                    case .asking?:
                        HStack(spacing: 8) {
                            ProgressView().controlSize(.small)
                            Text("Asking \(who)'s devices. Open Vulti on one of them.").font(.body).foregroundStyle(Palette.onSurface)
                        }
                    case .given?:
                        Text(status?.code ?? "").font(.title.monospacedDigit().weight(.semibold)).foregroundStyle(Palette.onSurface)
                        Text("\(status?.remaining ?? 0) s left").font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                        if let next = status?.next {
                            // Sent with the code: the one after it, for when this one runs out before it is typed.
                            Text("Next: \(next)").font(.callout.monospacedDigit()).foregroundStyle(Palette.onSurfaceVariant)
                                .textSelection(.enabled)
                        }
                    case .declined?:
                        Text("\(owner.isEmpty ? "The owner" : owner) declined.").font(.body).foregroundStyle(Palette.onSurface)
                    case .noAnswer?:
                        Text("No answer. Ask \(who) to open Vulti, then try again.").font(.body).foregroundStyle(Palette.onSurface)
                    case .expired?:
                        Text("Expired.").font(.body).foregroundStyle(Palette.onSurface)
                    case nil:
                        Text("Needed. Only the owner has it").font(.body).foregroundStyle(Palette.onSurface)
                    }
                }
                Spacer(minLength: 0)
                if status?.state == .given, let code = status?.code {
                    Button { Clipboard.copy(code, secret: true); onCopy?() } label: {
                        Image(systemName: "doc.on.doc").font(.title3).foregroundStyle(Palette.onSurfaceVariant)
                            .frame(width: 32, height: 32).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel("Copy")
                } else if status?.state != .asking {
                    Button(status == nil ? "Ask for code" : "Ask for code again") {
                        askId = CodeAsks.shared.ask(host: login.site, username: login.username)
                    }
                    .buttonStyle(.plain)
                    .font(.body.weight(.semibold))
                    .foregroundStyle(Palette.primary)
                }
            }
            .padding(.horizontal, 18).padding(.vertical, 12)
        }
        .onAppear {
            // An ask still open or answered for this login (from the browser too) shows here.
            if askId == nil { askId = CodeAsks.shared.latest(host: login.site, username: login.username) }
        }
    }
}

/// "<member> asks for the 2FA code" on an owner device (SPEC.md 6.30), or,
/// with another device's piece, "Send <member> the 2FA code?".
struct MemberAskSheet: View {
    @ObservedObject var model: AppModel
    let ask: AppModel.MemberAsk

    var body: some View {
        let cur = model.memberAsk?.id == ask.id ? model.memberAsk! : ask
        let a = cur.ask
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 4) {
                Text(cur.phase == .sent ? "Sent to \(a.member)"
                     : a.theirs != nil && a.memberId.isEmpty ? "Send \(a.member) the 2FA code?"
                     : a.agent != nil ? "\(a.member)'s agent asks for the 2FA code" : "\(a.member) asks for the 2FA code")
                    .font(.title3.weight(.semibold)).foregroundStyle(Palette.onSurface)
                (Text(a.host).foregroundStyle(Palette.primary)
                 + Text(a.username.isEmpty ? "" : " · \(a.username)").foregroundStyle(Palette.onSurfaceVariant))
                    .font(.callout)
            }
            switch cur.phase {
            case .sent:
                if let g = cur.given { SentCodes(given: g) }
                Button { model.closeMemberAsk() } label: { Text("Done").frame(maxWidth: .infinity) }
                    .buttonStyle(.borderedProminent).controlSize(.large)
            case .otherDevice:
                Text("Approve on your other device too.").font(.callout).foregroundStyle(Palette.onSurface)
                Button("Done") { model.closeMemberAsk() }.frame(maxWidth: .infinity)
            case .waiting, .sending, .noCode:
                if cur.phase == .noCode {
                    Text("No code here for this login.").font(.callout).foregroundStyle(Palette.onSurfaceVariant)
                }
                Button { Task { await model.sendMemberCode() } } label: {
                    Text("Send code").frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(cur.phase == .sending)
                Button("Decline") { model.declineMemberAsk() }.frame(maxWidth: .infinity)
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

/// What Send code gave a member, as sent: the current code with the seconds
/// it had left, and the next one.
struct SentCodes: View {
    let given: CodeAsks.Given

    private func spaced(_ c: String) -> String { c.count == 6 ? "\(c.prefix(3)) \(c.suffix(3))" : c }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(spaced(given.code))
                .font(.system(size: 40, weight: .medium, design: .monospaced)).monospacedDigit()
                .foregroundStyle(Palette.onSurface).textSelection(.enabled)
            Text(given.next.map { "\(given.left) s left · then \(spaced($0))" } ?? "\(given.left) s left")
                .font(.footnote).monospacedDigit().foregroundStyle(Palette.onSurfaceVariant)
        }
        .frame(maxWidth: .infinity, alignment: .center)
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
    private let tick = Timer.publish(every: 1, on: .main, in: .common).autoconnect()

    var body: some View {
        HStack(spacing: 18) {
            VStack(alignment: .leading, spacing: 2) {
                // A card's CVV (`fixed`, SPEC.md 6.24) shows the same way, as "CVV".
                Text(totp.fixed ? "CVV" : "One-time code").font(.caption).foregroundStyle(Palette.onSurfaceVariant)
                if totp.isPiece {
                    // This device's piece only: the code shows on another device of the vault.
                    // A one-device vault has no other device (SPEC.md 6.27): its key opens the vault.
                    Text(oneDevice ? "Open the vault with your key to see it" : "On your other device: open Vulti there")
                        .font(.body).foregroundStyle(Palette.onSurfaceVariant)
                } else if failed {
                    Text("Invalid code").font(.body).foregroundStyle(Palette.error)
                } else {
                    Text(grouped(code))
                        .font(large ? .largeTitle.monospaced().weight(.medium) : .title3.monospaced().weight(.medium))
                        .monospacedDigit()
                        .foregroundStyle(Palette.onSurface)
                        .textSelection(.enabled)
                }
            }
            Spacer(minLength: 0)
            if !failed && !totp.isPiece {
                // A CVV does not roll over: no countdown.
                if !totp.fixed { CountdownRing(remaining: remaining, period: period) }
                Button { Clipboard.copy(code, secret: true); onCopy?() } label: {
                    Image(systemName: "doc.on.doc")
                        .font(.title3).foregroundStyle(Palette.onSurfaceVariant)
                        .frame(width: 32, height: 32).contentShape(Rectangle())
                }
                .buttonStyle(.press)
                .disabled(code.isEmpty)
                .accessibilityLabel("Copy code")
            }
        }
        // Large (Show code's card): room around the digits.
        .padding(.horizontal, large ? 24 : 18).padding(.vertical, large ? 20 : 12)
        .onAppear(perform: refresh)
        .onReceive(tick) { _ in refresh() }
    }

    private func refresh() {
        do {
            let c = try totpCode(totp: totp, unixSeconds: UInt64(Date().timeIntervalSince1970))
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
                    Text("\(offer.ownerName) shared logins with you")
                        .font(.headline)
                        .multilineTextAlignment(.center)
                    Button("Use") { model.useOffer(offer) }.buttonStyle(SecondaryStyle())
                    Button("Not now") { model.putOff(offer) }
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
                Hint("Shared by \(from)")
                Button("Leave") { leaving = true }
                    .buttonStyle(.press)
                    .font(.callout.weight(.semibold))
                    .foregroundStyle(Palette.error)
            }
            // Automatic sync: the same line whether or not anything changed.
            if let at = model.memberUpdated {
                Hint("Updated \(at.formatted(date: .omitted, time: .shortened))")
            }
        }
        .confirmationDialog("Remove the shared logins from this device?", isPresented: $leaving,
                            titleVisibility: .visible) {
            Button("Leave", role: .destructive) { model.leaveSharing() }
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
                    Text("Drop to save in your vault").font(.title2.weight(.semibold))
                    Text("Joins the vault at next unlock").foregroundStyle(.secondary)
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
        .accessibilityLabel(send.receiving ? "Sending, \(send.done) of \(send.total)" : "Waiting for \(send.name)")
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
        let items = [("qrcode.viewfinder", "Scanned"), ("checkmark", "Their OK"), ("arrow.down", "Sent")]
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
