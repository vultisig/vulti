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
        guard RustCore.cards else { return CardScanBefore.read(lines) }
        let found = readCardFront(lines: lines)
        // The core says where the number is, so that it sends none back.
        let number = found.number.map { place in
            let digits = lines.lazy.flatMap(\.unicodeScalars).filter { ("0"..."9").contains($0) }
            return String(String.UnicodeScalarView(digits.dropFirst(Int(place.skip)).prefix(Int(place.count))))
        }
        return Found(cardholder: found.cardholder, number: number, expiry: found.expiry)
    }
}

/// The parser as it was written here, for `RustCore.cards` off.
enum CardScanBefore {
    /// Words on a card that are not a cardholder's name.
    private static let notNames: Set<String> = [
        "VISA", "MASTERCARD", "MAESTRO", "ELECTRON", "AMEX", "AMERICAN", "EXPRESS", "DISCOVER", "UNIONPAY", "JCB",
        "DINERS", "CLUB", "DEBIT", "CREDIT", "PREPAID", "VALID", "THRU", "THROUGH", "FROM", "EXPIRES", "EXPIRY",
        "EXP", "GOOD", "UNTIL", "MONTH", "YEAR", "MEMBER", "SINCE", "CARD", "BANK", "PLATINUM", "GOLD", "CLASSIC",
        "BUSINESS", "CORPORATE", "WORLD", "ELITE", "SIGNATURE", "INFINITE", "REWARDS", "CONTACTLESS", "STANDARD",
        "PREMIER", "CUSTOMER", "AUTHORIZED", "AUTHORISED", "UNION", "FINANCIAL", "TRUST", "SAVINGS", "INTERNATIONAL",
    ]

    static func read(_ lines: [String]) -> CardScan.Found {
        let lines = lines.flatMap { $0.components(separatedBy: .newlines) }
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
        return CardScan.Found(cardholder: cardholder(lines), number: number(lines), expiry: expiry(lines))
    }

    /// The longest run of 13 to 19 digits in groups (spaces or dashes
    /// between) that passes the Luhn check; also across two neighbouring
    /// lines, as a number read in two pieces.
    static func number(_ lines: [String]) -> String? {
        let pairs = lines.indices.dropLast().map { lines[$0] + " " + lines[$0 + 1] }
        return longestCardNumber(in: lines) ?? longestCardNumber(in: pairs)
    }

    private static func longestCardNumber(in texts: [String]) -> String? {
        var best: String?
        for text in texts {
            // Groups of digits; a group joins the one before when only
            // spaces or dashes are between them.
            guard let re = try? NSRegularExpression(pattern: #"\d+"#) else { return nil }
            let ns = text as NSString
            let groups = re.matches(in: text, range: NSRange(location: 0, length: ns.length)).map(\.range)
            for start in groups.indices {
                var digits = ""
                for j in start..<groups.count {
                    if j > start {
                        let gap = ns.substring(with: NSRange(location: NSMaxRange(groups[j - 1]),
                                                             length: groups[j].location - NSMaxRange(groups[j - 1])))
                        guard gap.count <= 3, gap.allSatisfy({ $0 == " " || $0 == "-" }) else { break }
                    }
                    digits += ns.substring(with: groups[j])
                    if digits.count > 19 { break }
                    if digits.count >= 13, luhn(digits), digits.count > (best?.count ?? 0) { best = digits }
                }
            }
        }
        return best
    }

    static func luhn(_ digits: String) -> Bool {
        let d = digits.compactMap(\.wholeNumberValue)
        guard d.count == digits.count, !d.isEmpty else { return false }
        var sum = 0
        for (i, v) in d.reversed().enumerated() {
            if i % 2 == 1 { sum += v * 2 > 9 ? v * 2 - 9 : v * 2 } else { sum += v }
        }
        return sum % 10 == 0
    }

    /// MM/YY or MM/YYYY, month 01 to 12: one by "VALID THRU", "EXP" or
    /// "GOOD THRU" (on its line or the line before), otherwise the latest
    /// (a "VALID FROM" date is earlier).
    static func expiry(_ lines: [String]) -> String? {
        var labelled: (Int, Int)?
        var latest: (Int, Int)?
        for (i, line) in lines.enumerated() {
            for date in matches(#"(?<!\d)(0[1-9]|1[0-2]) ?[/\-] ?(\d{4}|\d{2})(?!\d)"#, in: line) {
                let parts = date.split(whereSeparator: { $0 == "/" || $0 == "-" })
                    .map { $0.trimmingCharacters(in: .whitespaces) }
                guard parts.count == 2, let m = Int(parts[0]), var y = Int(parts[1]) else { continue }
                if y >= 2000 { y -= 2000 }
                guard (0...99).contains(y) else { continue }
                let near = [line, i > 0 ? lines[i - 1] : ""].contains { isExpiryLabel($0) }
                if near, labelled == nil { labelled = (m, y) }
                if latest.map({ ($0.1, $0.0) < (y, m) }) ?? true { latest = (m, y) }
            }
        }
        guard let (m, y) = labelled ?? latest else { return nil }
        return String(format: "%02d/%02d", m, y)
    }

    private static func isExpiryLabel(_ line: String) -> Bool {
        let u = line.uppercased()
        return ["THRU", "THROUGH", "EXP", "GOOD", "UNTIL"].contains { u.contains($0) }
    }

    /// A line of two to four words in capitals, letters only (and . ' -),
    /// none of them a network's, a bank's or a label's word; the last such
    /// line, as the name is printed below the bank's.
    static func cardholder(_ lines: [String]) -> String? {
        var found: String?
        for line in lines {
            let words = line.split(separator: " ").map(String.init)
            guard (2...4).contains(words.count), line.count <= 32 else { continue }
            let ok = words.allSatisfy { w in
                w.contains(where: \.isLetter)
                    && w.allSatisfy { ($0.isLetter && $0.isUppercase) || ".'-".contains($0) }
                    && !notNames.contains(w.filter(\.isLetter))
            }
            guard ok, words.filter({ $0.filter(\.isLetter).count >= 2 }).count >= 2 else { continue }
            found = words.joined(separator: " ")
        }
        return found
    }

    private static func matches(_ pattern: String, in text: String) -> [String] {
        guard let re = try? NSRegularExpression(pattern: pattern) else { return [] }
        let ns = text as NSString
        return re.matches(in: text, range: NSRange(location: 0, length: ns.length)).map { ns.substring(with: $0.range) }
    }
}
