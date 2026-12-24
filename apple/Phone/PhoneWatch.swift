import Foundation

/// The paired watch (`WatchPort`): WatchConnectivity and this iPhone's radios.
final class PhoneWatch: WatchPort {
    private let system = SystemLink()
    let radio: NearRadio = DeviceRadio()
    var link: WatchLink { system.link }
    var reachable: Bool { system.reachable }
    var hasWatch: Bool { system.hasWatch }
    var hasWatchApp: Bool { system.hasWatchApp }
    func activate(changed: @escaping @Sendable () -> Void) { system.activate(changed: changed) }
}
