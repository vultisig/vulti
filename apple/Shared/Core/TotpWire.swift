import Foundation

/// A code (or a piece of one) as messages carry it.
enum TotpWire {
    static func json(_ t: Totp) -> JSON {
        let alg: String
        switch t.algorithm {
        case .sha1: alg = "SHA1"
        case .sha256: alg = "SHA256"
        case .sha512: alg = "SHA512"
        }
        var j: JSON = ["secret": t.secret, "piece": Int(t.piece), "issuer": t.issuer, "account": t.account,
                       "digits": Int(t.digits), "period": Int(t.period), "algorithm": alg]
        // A card's CVV (SPEC.md 6.24): the value itself, not a time-based code.
        if t.fixed { j["fixed"] = true }
        return j
    }

    static func totp(_ v: Any?) -> Totp? {
        guard let o = v as? JSON, let secret = o["secret"] as? String, (1...256).contains(secret.count),
              let piece = (o["piece"] as? NSNumber)?.intValue, (1...255).contains(piece),
              let digits = (o["digits"] as? NSNumber)?.intValue, (6...8).contains(digits),
              let period = (o["period"] as? NSNumber)?.intValue else { return nil }
        let alg: TotpAlgorithm
        switch o["algorithm"] as? String {
        case "SHA1": alg = .sha1
        case "SHA256": alg = .sha256
        case "SHA512": alg = .sha512
        default: return nil
        }
        return Totp(secret: secret, issuer: o["issuer"] as? String ?? "", account: o["account"] as? String ?? "",
                    digits: UInt8(digits), period: UInt32(min(max(period, 1), 3600)), algorithm: alg,
                    piece: UInt8(piece), alone: false, fixed: o["fixed"] as? Bool == true)
    }
}
