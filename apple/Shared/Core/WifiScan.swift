// Scan on the Wi-Fi form (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
// keys"): a join-network QR code (a router's sticker, another phone's Share
// Wi-Fi) into the form's fields. The core reads the code; this is what the
// form takes from it. Pure, so the harness checks it (VultiHarness --wifi-scan).
import Foundation

enum WifiScan {
    struct Found: Equatable {
        /// The network name, as the core titles it.
        var title: String
        /// The Wi-Fi kind's fields, all three: an open network's password
        /// is empty, so a scan over an old one clears it.
        var fields: [String: String]
    }

    /// nil: not a Wi-Fi code.
    static func read(_ text: String) -> Found? {
        guard let item = wifiFromQr(text: text), item.kind == "wifi" else { return nil }
        let f = item.fields
        return Found(title: item.title, fields: ["ssid": f["ssid"] ?? "", "password": f["password"] ?? "",
                                                 "security": f["security"] ?? "None"])
    }

    /// The form after a scan: the fields replaced, the name only if empty.
    static func fill(title: String, values: [String: String], with found: Found) -> (title: String, values: [String: String]) {
        let keep = !title.trimmingCharacters(in: .whitespaces).isEmpty
        return (keep ? title : found.title, values.merging(found.fields) { $1 })
    }
}
