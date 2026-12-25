// "Scan card" (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"):
// from the lines of text read off the front of a card, the cardholder, the
// number and the expiry. Never the CVV: it is on the back, and the user
// types it. The parser is the core's (`card_scan.rs`); the harness checks it
// (VultiHarness --card-scan).
import Foundation

enum CardScan {
    struct Found: Equatable {
        var cardholder: String?
        /// Digits only, passing the Luhn check.
        var number: String?
        /// MM/YY.
        var expiry: String?

        var isEmpty: Bool { cardholder == nil && number == nil && expiry == nil }

        /// The card form's fields that were read (keys of the core's card kind).
        var fields: [String: String] {
            var f: [String: String] = [:]
            if let cardholder { f["cardholder"] = cardholder }
            if let number { f["number"] = number }
            if let expiry { f["expiry"] = expiry }
            return f
        }
    }

    static func read(_ lines: [String]) -> Found {
        let found = readCardFront(lines: lines)
        // The core says where the number is, so that it sends none back.
        let number = found.number.map { place in
            let digits = lines.lazy.flatMap(\.unicodeScalars).filter { ("0"..."9").contains($0) }
            return String(String.UnicodeScalarView(digits.dropFirst(Int(place.skip)).prefix(Int(place.count))))
        }
        return Found(cardholder: found.cardholder, number: number, expiry: found.expiry)
    }
}
