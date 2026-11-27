// Every screen of docs/APP-UI.md, the same code on Mac and iPhone.
import SwiftUI

struct RootView: View {
    @ObservedObject var model: AppModel

    var body: some View {
        ZStack(alignment: .bottom) {
            content.frame(maxWidth: .infinity, maxHeight: .infinity)
            if model.keyStorage == .software {
                Text("software key")
                    .font(.caption2)
                    .foregroundStyle(.orange)
                    .padding(.bottom, 4)
                    .allowsHitTesting(false)
            }
        }
        .sheet(item: Binding(get: { model.screen == .unlocked ? nil : model.draft },
                             set: { if $0 == nil { model.finishDraft(saved: false) } })) { d in
            // Locked: Site, Username, Password, Save.
            EntryForm(model: model, editing: nil, draft: d, locked: true)
        }
        .alert("Error", isPresented: Binding(get: { model.error != nil }, set: { if !$0 { model.error = nil } })) {
            Button("OK") { model.error = nil }
        } message: {
            Text(model.error ?? "")
        }
    }

    private var wifiHint: String? { model.onWifi ? nil : "No Wi-Fi. Join the Mac's network" }

    @ViewBuilder private var content: some View {
        switch model.screen {
        case .loading:
            ProgressView()
        case .noVault:
            VStack(spacing: 16) {
                if model.isMac {
                    Primary("Create vault") { model.createVault() }
                    Hint("Have 2 phones ready, on this Wi-Fi")
                } else {
                    Primary("Scan", systemImage: "qrcode.viewfinder") { model.scan() }
                    Hint(wifiHint ?? "Click Create vault on your Mac first")
                }
            }
            .padding()
        case .setupQR(let slot, let qr):
            VStack(spacing: 24) {
                Guide(title: slot == 2 ? "Scan with phone 1" : "Now scan with phone 2")
                QRImage(text: qr)
                Button("Cancel", role: .cancel) { model.done() }
            }
            .padding(32)
        case .working(let title, let hint, let done):
            VStack(spacing: 24) {
                if done {
                    Image(systemName: "checkmark.circle.fill").font(.system(size: 72)).foregroundStyle(.green)
                } else {
                    ProgressView().controlSize(.large)
                }
                Guide(title: title, hint: wifiHint ?? hint)
                Button("Cancel", role: .cancel) { model.done() }
            }
            .padding()
        case .scanning:
            #if os(iOS)
            ZStack(alignment: .bottom) {
                QRScanner { model.scanned($0) }.ignoresSafeArea()
                VStack(spacing: 16) {
                    Text(wifiHint ?? "Point at the Vulti code")
                        .font(.callout.weight(.medium))
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .background(.ultraThinMaterial, in: Capsule())
                    Button("Cancel") { model.done() }
                        .buttonStyle(.borderedProminent).tint(.gray).controlSize(.large)
                }
                .padding(.bottom, 40)
            }
            #else
            EmptyView()
            #endif
        case .hosting(let qr):
            VStack(spacing: 24) {
                Guide(title: model.isMac ? "Scan with a phone" : "Scan with your other phone")
                QRImage(text: qr)
                Button("Cancel", role: .cancel) { model.done() }
            }
            .padding(32)
        case .approve(let name):
            VStack(spacing: 24) {
                ProgressView().controlSize(.large)
                Guide(title: "Unlock with \(name)?")
                Button("Cancel", role: .cancel) { model.done() }
            }
            .padding()
        case .failed(let why):
            VStack(spacing: 24) {
                Image(systemName: "xmark.circle.fill").font(.system(size: 72)).foregroundStyle(.red)
                Guide(title: why)
                Primary("Done") { model.done() }
            }
            .padding()
        case .locked:
            LockedHome(model: model)
        case .unlocked:
            VaultList(model: model)
        }
    }
}

/// Locked home: Get, Add, Unlock.
struct LockedHome: View {
    @ObservedObject var model: AppModel
    @State private var site = ""
    @State private var result: GetOutcome?
    @State private var asked = ""
    @State private var busy = false
    @Environment(\.scenePhase) private var phase

    var body: some View {
        VStack(spacing: 20) {
            Spacer(minLength: 0)
            VStack(spacing: 12) {
                HStack {
                    TextField("Site, e.g. bank.com", text: $site)
                        .textFieldStyle(.roundedBorder)
                        .plainEntry()
                        #if os(iOS)
                        .keyboardType(.URL)
                        .submitLabel(.search)
                        #endif
                        .onSubmit(get)
                    Button("Get", action: get)
                        .buttonStyle(.bordered)
                        .disabled(site.trimmingCharacters(in: .whitespaces).isEmpty || busy)
                }
                .frame(maxWidth: 420)
                if let result {
                    switch result {
                    case .found(let creds):
                        VStack(spacing: 12) {
                            ForEach(Array(creds.enumerated()), id: \.offset) { _, c in
                                VStack(spacing: 6) {
                                    CopyRow(label: "Username", value: c.username)
                                    CopyRow(label: "Password", value: c.password, secret: true)
                                }
                                .padding(12)
                                .background(.quaternary.opacity(0.5), in: RoundedRectangle(cornerRadius: 10))
                            }
                        }
                        .frame(maxWidth: 420)
                    case .none:
                        VStack(spacing: 8) {
                            Text("None found").foregroundStyle(.secondary)
                            Button("Add") { openAdd(site: asked) }
                        }
                    }
                }
            }
            Spacer(minLength: 0)
            VStack(spacing: 8) {
                Button("Add") { openAdd(site: "") }.buttonStyle(.bordered)
                if let notice = model.notice { Hint(notice) }
            }
            VStack(spacing: 12) {
                if model.isMac {
                    Primary("Unlock") { model.showCode() }
                    Hint("Needs one of your phones")
                } else {
                    Primary("Scan", systemImage: "qrcode.viewfinder") { model.scan() }
                    Button("Show code") { model.showCode() }
                    Hint(model.onWifi ? "Unlock: scan the code on your Mac or other phone"
                                      : "No Wi-Fi. Join the Mac's network")
                }
            }
            .padding(.bottom, 24)
        }
        .padding()
        .onDisappear(perform: clear)
        // Not on .inactive: the Face ID sheet makes the scene inactive.
        .onChange(of: phase) { _, p in if p == .background { clear() } }
        .onChange(of: site) { _, s in if s != asked { result = nil } }
    }

    private func get() {
        let s = site.trimmingCharacters(in: .whitespaces)
        guard !s.isEmpty, !busy else { return }
        busy = true
        model.notice = nil
        Task {
            let r = await model.get(s)
            busy = false
            asked = s
            result = r
        }
    }

    private func openAdd(site: String) {
        Task { _ = await model.requestAdd(AddDraft(site: site)) }
    }

    /// Found logins are cleared when leaving the screen.
    private func clear() {
        result = nil
        site = ""
        asked = ""
    }
}
