import NetworkExtension

/// Join on a Wi-Fi network's detail (docs/APP-UI.md "Cards, IDs, Wi-Fi,
/// notes and SSH keys"): iOS joins it and remembers it, as if it had been
/// picked in Settings > Wi-Fi. iOS asks the user first.
enum WifiJoin {
    /// "Joined <name>", the reason it could not, or nil when the user said no.
    /// A password means WPA (WPA2 or WPA3); none, an open network.
    static func join(ssid: String, password: String) async -> String? {
        let config = password.isEmpty ? NEHotspotConfiguration(ssid: ssid)
            : NEHotspotConfiguration(ssid: ssid, passphrase: password, isWEP: false)
        config.joinOnce = false
        do {
            try await NEHotspotConfigurationManager.shared.apply(config)
        } catch let error as NSError where error.domain == NEHotspotConfigurationErrorDomain {
            switch NEHotspotConfigurationError(rawValue: error.code) {
            case .alreadyAssociated: break
            case .userDenied: return nil
            default: return error.localizedDescription
            }
        } catch {
            return error.localizedDescription
        }
        return tr("Joined {0}", ssid)
    }
}
