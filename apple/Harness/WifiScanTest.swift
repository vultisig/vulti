// Scan on the Wi-Fi form (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH
// keys"): a join-network code into the form (Shared/Core/WifiScan.swift).
import Foundation

enum WifiScanTest {
    static func run() {
        let home = WifiScan.read(#"WIFI:T:WPA;S:Home\;5G;P:pa\:ss;;"#)
        check(home == WifiScan.Found(title: "Home;5G", fields: ["ssid": "Home;5G", "password": "pa:ss", "security": "WPA"]),
              "wifi scan: a router's code, with escapes")
        check(WifiScan.read("wifi:P:pw123;S:Office;T:SAE;H:true;;")?.fields == ["ssid": "Office", "password": "pw123", "security": "WPA"],
              "wifi scan: a phone's Share Wi-Fi code (any order, lower case, WPA3)")
        check(WifiScan.read("WIFI:S:Cafe;T:nopass;;")?.fields == ["ssid": "Cafe", "password": "", "security": "None"],
              "wifi scan: an open network, with an empty password")
        check(WifiScan.read("https://example.com") == nil && WifiScan.read("otpauth://totp/x?secret=AAAA") == nil
              && WifiScan.read("WIFI:T:WPA;P:x;;") == nil, "wifi scan: other codes, and one with no network name, are not Wi-Fi codes")

        let cafe = WifiScan.read("WIFI:S:Cafe;T:nopass;;")!
        let blank = WifiScan.fill(title: " ", values: ["password": "old"], with: cafe)
        check(blank.title == "Cafe" && blank.values["password"] == "", "wifi scan: an empty name takes the network's; the old password goes")
        let named = WifiScan.fill(title: "Upstairs", values: [:], with: cafe)
        check(named.title == "Upstairs" && named.values["ssid"] == "Cafe", "wifi scan: a name already typed is kept")
        print("wifi scan: ok")
    }
}
