// The watch app's state: what it helps, whether it can, and the question
// when its phone asks it to join. The engine is CosignWatch (Shared/Core).
import Foundation
import LocalAuthentication
import SwiftUI
import WatchKit

/// A value read on any thread.
private final class Shared<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var _value: T
    init(_ v: T) { _value = v }
    var value: T { get { lock.withLock { _value } } set { lock.withLock { _value = newValue } } }
}

@MainActor
final class WatchModel: ObservableObject {
    /// One vault this watch helps.
    struct Helps: Identifiable, Equatable {
        let vaultKey: Data
        let phone: String
        var id: Data { vaultKey }
    }

    /// Joining, over everything else.
    enum Joining: Equatable {
        case ask(phone: String)
        case adding
        case done(phone: String)
        case failed(String)
    }

    @Published private(set) var helps: [Helps] = []
    @Published var joining: Joining?
    @Published private(set) var connected = false
    /// Nothing can be kept here: the watch has no passcode.
    @Published private(set) var noPasscode = false
    /// The last answer that was no: gone at the next yes, or after a while.
    @Published private(set) var trouble: String?
    /// "Unlocked" or "Code sent", for ten seconds.
    @Published private(set) var helped: String?

    private let secrets = PasscodeKeychain(service: "org.vulti.app.watch")
    private lazy var store = CosignerStore(secrets: secrets)
    private let system = SystemLink()
    private let front = Shared(false)
    private let identity = Shared<IdentityKeyProvider?>(nil)
    private var engine: CosignWatch!
    private var answer: OneShot<String?>?
    private var fade: Task<Void, Never>?
    private var troubleFade: Task<Void, Never>?

    init() {
        let front = self.front, identity = self.identity
        engine = CosignWatch(link: system.link, identity: { identity.value }, store: store, radio: DeviceRadio(),
                             hooks: CosignWatch.Hooks(
            ask: { [weak self] phone in await self?.ask(phone) ?? nil },
            joined: { [weak self] e in Task { @MainActor in self?.joined(e) } },
            changed: { [weak self] in Task { @MainActor in self?.refresh() } },
            event: { [weak self] e in Task { @MainActor in self?.event(e) } },
            foreground: { front.value }))
        system.activate { [weak self] in Task { @MainActor in self?.reach() } }
    }

    /// In front: also while the wrist is down and the screen dimmed (`inactive`).
    func phase(_ p: ScenePhase) {
        front.value = p != .background
        switch p {
        case .active:
            load()
            reach()
        case .background:
            engine.close()
            refresh()
        default: break
        }
    }

    /// The identity: made at the first launch on a watch with a passcode, kept from then on.
    private func load() {
        noPasscode = !LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: nil)
        if identity.value == nil, !noPasscode {
            // With a share here and no identity the phone would not know this watch: nothing is made.
            if case .ready(let id, _) = IdentityLoader.loadOrCreate(secrets, vaultHere: !store.all().isEmpty) { identity.value = id }
        }
        refresh()
    }

    /// The phone's app is there: it is told that this one is in front, and offers a session.
    private func reach() {
        // Out of reach the phone has ended the session, and could not say so.
        if !system.reachable { engine.close() }
        else if front.value, identity.value != nil, !engine.connected { system.link.here() }
        refresh()
    }

    private func refresh() {
        let phones = UserDefaults.standard.dictionary(forKey: "phones") as? [String: String] ?? [:]
        let now = store.all().map { s in
            Helps(vaultKey: s.vaultKey, phone: phones[s.account] ?? s.names.min { $0.key < $1.key }?.value ?? DeviceNames.fallback)
        }
        if now != helps { helps = now }
        connected = engine.connected
        if connected, trouble == Self.open(helps.first?.phone) { trouble = nil }
    }

    private static func open(_ phone: String?) -> String { tr("Open Vulti on {0}", phone.map(DeviceNames.display) ?? tr("your iPhone")) }

    var phone: String { helps.first.map { DeviceNames.display($0.phone) } ?? tr("your iPhone") }

    /// The screen's one line: what it just did, "Ready", or what to do.
    var status: String {
        if noPasscode { return tr("Set a passcode") }
        if helps.isEmpty { return tr("Add on your iPhone") }
        return trouble ?? helped ?? (connected ? tr("Ready") : Self.open(phone))
    }
    var ready: Bool { connected && !noPasscode && trouble == nil }

    // MARK: joining

    private func ask(_ phone: String) async -> String? {
        WKInterfaceDevice.current().play(.notification)
        let a = OneShot<String?>()
        answer = a
        host = phone
        joining = .ask(phone: phone)
        return (try? await a.wait()) ?? nil
    }
    private var host = ""

    /// Be a co-signer (its name), or Cancel (nil).
    func answer(_ name: String?) {
        guard let a = answer else { return }
        answer = nil
        joining = name == nil ? nil : .adding
        a.resolve(name.map { DeviceNames.clean($0) ?? Self.ownName })
    }

    static var ownName: String { DeviceNames.clean(WKInterfaceDevice.current().name) ?? "Apple Watch" }

    private func joined(_ e: Error?) {
        if let e {
            WKInterfaceDevice.current().play(.failure)
            joining = .failed((e as? ProtocolError) == .denied ? tr("Not added") : e is StorageError ? tr("Couldn't save") : tr("Try again on {0}", host))
            clearSoon(5)
            return
        }
        // Named as the phone names itself, whichever of the vault's devices it is.
        var phones = UserDefaults.standard.dictionary(forKey: "phones") as? [String: String] ?? [:]
        for s in store.all() where phones[s.account] == nil { phones[s.account] = host }
        UserDefaults.standard.set(phones, forKey: "phones")
        WKInterfaceDevice.current().play(.success)
        joining = .done(phone: host)
        refresh()
        clearSoon(2, orReadyBy: 8)
    }

    /// What came of joining goes by itself, unless something else is on the screen by then.
    /// "Added" waits a little longer for the first session, so "Ready" follows it.
    private func clearSoon(_ seconds: Int, orReadyBy last: Int = 0) {
        let shown = joining
        Task {
            var t = 0
            while t < seconds || (t < last && !connected) {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                t += 1
            }
            if joining == shown { joining = nil }
        }
    }

    // MARK: helping

    private func event(_ e: CosignerServe.Event) {
        switch e {
        case .unlocked: help(tr("Unlocked"))
        case .code: help(tr("Code sent"))
        case .refused(_, let reason):
            switch reason {
            case "far": say(tr("Too far from {0}", phone))
            case "epoch": say(tr("Add again on {0}", phone))
            case "locked": say(tr("Watch locked"))
            default: break
            }
        }
    }

    private func help(_ line: String) {
        WKInterfaceDevice.current().play(.success)
        trouble = nil
        helped = line
        fade?.cancel()
        fade = Task {
            try? await Task.sleep(nanoseconds: 10_000_000_000)
            if !Task.isCancelled { helped = nil }
        }
    }

    private func say(_ line: String) {
        trouble = line
        troubleFade?.cancel()
        troubleFade = Task {
            try? await Task.sleep(nanoseconds: 10_000_000_000)
            if !Task.isCancelled { trouble = nil }
        }
    }

    /// Stop being a co-signer: the share goes.
    func stop(_ h: Helps) {
        engine.stop(vaultKey: h.vaultKey)
        var phones = UserDefaults.standard.dictionary(forKey: "phones") as? [String: String] ?? [:]
        phones[CosignerState.account(h.vaultKey)] = nil
        UserDefaults.standard.set(phones, forKey: "phones")
        trouble = nil; helped = nil
        refresh()
    }
}
