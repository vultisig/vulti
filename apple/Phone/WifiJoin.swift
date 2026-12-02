import NetworkExtension

/// Join on a Wi-Fi network's detail (docs/APP-UI.md "Cards, IDs, Wi-Fi,
/// notes and SSH keys"): iOS joins it and remembers it, as if it had been
/// picked in Settings > Wi-Fi. iOS asks the user first.
enum WifiJoin {
    /// "Joined <name>", the reason it could not, or nil when the user said no.
    static func join(ssid: String, password: String, security: String) async -> String? {
        let config: NEHotspotConfiguration
        if security == "None" || password.isEmpty {
            config = NEHotspotConfiguration(ssid: ssid)
        } else {
            config = NEHotspotConfiguration(ssid: ssid, passphrase: password, isWEP: security == "WEP")
        }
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
        return "Joined \(ssid)"
    }
}
