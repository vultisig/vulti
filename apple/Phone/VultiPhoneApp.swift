import SwiftUI
import UIKit

@main
struct VultiPhoneApp: App {
    @StateObject private var model = AppModel(platform: PhonePlatform.info)
    @Environment(\.scenePhase) private var phase

    var body: some Scene {
        WindowGroup {
            RootView(model: model)
                .background(ActivityWatcher { model.activity() })
                .onAppear { AppCover.shared.start() }
        }
        .onChange(of: phase) { _, p in
            // Phones lock when the app goes to the background, unless mid pair, share or sync (`AppModel.midFlow`).
            if p == .background { PhonePlatform.lockInBackground(model) }
            // Automatic sync runs only while the app is in the foreground.
            if p == .active { model.cameToForeground() }
        }
    }
}

enum PhonePlatform {
    /// Shared with the AutoFill extension: the quick store file and its
    /// device key.
    static let appGroup = PhoneShared.appGroup

    static var sharedKeychainGroup: String? {
        Bundle.main.object(forInfoDictionaryKey: "VultiSharedKeychainGroup") as? String
    }

    static var info: PlatformInfo {
        let dir = VaultStore.appSupport()
        let shared = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroup)
            .map { SharedContainer(dir: $0) }
        let quickSecrets: SecretStore = sharedKeychainGroup.map {
            KeychainStore(service: PhoneShared.keychainService, accessGroup: $0)
        } ?? KeychainStore(service: PhoneShared.appService)
        return PlatformInfo(isMac: false,
                            deviceName: UIDevice.current.name,
                            store: VaultStore(dir: dir, secrets: KeychainStore(service: PhoneShared.appService),
                                              shared: shared, quickSecrets: quickSecrets),
                            watch: PhoneWatch())
    }

    /// Lock (sending `bye`) with a little background time so it goes out.
    @MainActor static func lockInBackground(_ model: AppModel) {
        let task = BackgroundTask()
        task.begin()
        model.backgrounded()
        endWhenNotSharing(model, task)
    }

    /// A pair, share or sync waits while the user is in another app (pasting
    /// a code there): the background time iOS allows (about 30 s) goes to it.
    @MainActor private static func endWhenNotSharing(_ model: AppModel, _ task: BackgroundTask) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) {
            if model.midFlow { endWhenNotSharing(model, task) } else { task.end() }
        }
    }
}

@MainActor private final class BackgroundTask {
    private var id = UIBackgroundTaskIdentifier.invalid
    func begin() {
        id = UIApplication.shared.beginBackgroundTask(withName: "lock") { [weak self] in
            MainActor.assumeIsolated { self?.end() }
        }
    }
    func end() {
        guard id != .invalid else { return }
        UIApplication.shared.endBackgroundTask(id)
        id = .invalid
    }
}

/// The picture iOS keeps for the app switcher is taken as the app goes to the
/// background: a plain window lies over everything then, sheets too, so no
/// password, code or key is in it (a pair or a share does not lock there).
@MainActor private final class AppCover {
    static let shared = AppCover()
    private var windows: [ObjectIdentifier: UIWindow] = [:]
    private var observers: [NSObjectProtocol] = []

    func start() {
        guard observers.isEmpty else { return }
        let center = NotificationCenter.default
        observers = [
            center.addObserver(forName: UIScene.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] n in
                let scene = n.object as? UIWindowScene
                MainActor.assumeIsolated { if let scene { self?.show(on: scene) } }
            },
            center.addObserver(forName: UIScene.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] n in
                let scene = n.object as? UIWindowScene
                MainActor.assumeIsolated { if let scene { self?.hide(on: scene) } }
            },
        ]
    }

    private func show(on scene: UIWindowScene) {
        guard windows[ObjectIdentifier(scene)] == nil else { return }
        let w = UIWindow(windowScene: scene)
        w.windowLevel = .alert + 1
        let page = UIViewController()
        page.view.backgroundColor = .systemBackground
        w.rootViewController = page
        w.isHidden = false
        w.layoutIfNeeded()
        windows[ObjectIdentifier(scene)] = w
    }

    private func hide(on scene: UIWindowScene) {
        windows.removeValue(forKey: ObjectIdentifier(scene))?.isHidden = true
    }
}

/// Reports every touch in the window (for auto-lock) without taking it.
private struct ActivityWatcher: UIViewRepresentable {
    let onTouch: () -> Void

    func makeUIView(context: Context) -> UIView {
        let v = Probe()
        v.onTouch = onTouch
        v.isUserInteractionEnabled = false
        return v
    }

    func updateUIView(_ uiView: UIView, context: Context) {}

    private final class Probe: UIView {
        var onTouch: (() -> Void)?
        private var installed = false
        override func didMoveToWindow() {
            super.didMoveToWindow()
            guard let window, !installed else { return }
            installed = true
            let g = TouchRecognizer(target: nil, action: nil)
            g.onTouch = { [weak self] in self?.onTouch?() }
            window.addGestureRecognizer(g)
        }
    }

    private final class TouchRecognizer: UIGestureRecognizer {
        var onTouch: (() -> Void)?
        override init(target: Any?, action: Selector?) {
            super.init(target: target, action: action)
            cancelsTouchesInView = false
            delaysTouchesBegan = false
            delaysTouchesEnded = false
        }
        override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent) {
            onTouch?()
            state = .failed
        }
    }
}
