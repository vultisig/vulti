// Import from another app over Apple's credential exchange (Passwords >
// Export to app, iOS / macOS 26+). The system launches Vulti with an
// `ASCredentialExchangeActivity` carrying a one-time token; the token
// buys the exported accounts once. Nothing is written to a file.
import AuthenticationServices
import Foundation

enum CredentialExchange {
    /// The token in a launch activity, if it is a credential exchange.
    static func token(_ activity: NSUserActivity) -> UUID? {
        guard activity.activityType == "ASCredentialExchangeActivity" else { return nil }
        return activity.userInfo?["ASCredentialImportToken"] as? UUID
    }

    /// The exported accounts for `token`. Fails if the token was already
    /// used or was meant for another app.
    @available(iOS 26.0, macOS 26.0, *)
    static func fetch(_ token: UUID) async throws -> ASExportedCredentialData {
        try await ASCredentialImportManager().importCredentials(token: token)
    }

    /// Every item as import rows: one per password, with its one-time-code
    /// setup and note in the notes; a note on its own as a note. Items with
    /// only passkeys, cards, IDs and the like are counted, not imported.
    @available(iOS 26.0, macOS 26.0, *)
    static func rows(_ data: ASExportedCredentialData) -> (rows: [ImportRow], unsupported: Int) {
        var rows: [ImportRow] = []
        var unsupported = 0
        for item in data.accounts.flatMap(\.items) {
            var logins: [ASImportableCredential.BasicAuthentication] = []
            var otps: [String] = []
            var notes: [String] = []
            for c in item.credentials {
                switch c {
                case .basicAuthentication(let b): logins.append(b)
                case .totp(let t): otps.append(otpauth(t, title: item.title))
                case .note(let n): notes.append(n.content.value)
                default: break
                }
            }
            let url = item.scope?.urls.first?.absoluteString ?? ""
            let note = notes.joined(separator: "\n")
            let otp = otps.joined(separator: "\n")
            if logins.isEmpty {
                if note.isEmpty && otp.isEmpty { unsupported += 1; continue }
                rows.append(ImportRow(title: item.title, url: url, notes: note, otp: otp))
                continue
            }
            for b in logins {
                rows.append(ImportRow(title: item.title, url: url, username: b.userName?.value ?? "",
                                      password: b.password?.value ?? "", notes: note, otp: otp))
            }
        }
        return (rows, unsupported)
    }

    /// The exported accounts as an import plan against `existing`.
    @available(iOS 26.0, macOS 26.0, *)
    static func plan(_ data: ASExportedCredentialData, existing: [Entry], now: UInt64 = VaultOps.now()) -> ImportPlan {
        let (r, unsupported) = rows(data)
        var plan = PasswordImport.plan(r, existing: existing, now: now)
        plan.unsupported = unsupported
        return plan
    }

    /// An `otpauth://totp/...` URI, the form authenticator apps scan.
    @available(iOS 26.0, macOS 26.0, *)
    static func otpauth(_ t: ASImportableCredential.TOTP, title: String) -> String {
        let issuer = (t.issuer?.isEmpty == false ? t.issuer : nil) ?? title
        let user = t.userName ?? ""
        let label = [issuer, user].filter { !$0.isEmpty }.joined(separator: ":")
        let allowed = CharacterSet.urlPathAllowed.subtracting(CharacterSet(charactersIn: "/?#"))
        var q = URLComponents()
        q.queryItems = [URLQueryItem(name: "secret", value: base32(t.secret))]
        if !issuer.isEmpty { q.queryItems?.append(URLQueryItem(name: "issuer", value: issuer)) }
        q.queryItems? += [
            URLQueryItem(name: "algorithm", value: t.algorithm.rawValue.uppercased()),
            URLQueryItem(name: "digits", value: String(t.digits)),
            URLQueryItem(name: "period", value: String(t.period)),
        ]
        return "otpauth://totp/\(label.addingPercentEncoding(withAllowedCharacters: allowed) ?? "")\(q.string ?? "")"
    }

    /// RFC 4648 base32 without padding.
    static func base32(_ data: Data) -> String {
        let alphabet = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZ234567")
        var out = "", buffer = 0, bits = 0
        for byte in data {
            buffer = ((buffer << 8) | Int(byte)) & 0xFFFF
            bits += 8
            while bits >= 5 {
                out.append(alphabet[(buffer >> (bits - 5)) & 31])
                bits -= 5
            }
        }
        if bits > 0 { out.append(alphabet[(buffer << (5 - bits)) & 31]) }
        return out
    }
}

// What an import read holds passwords (PasswordImport.swift, which stands
// without the rest of the app's files): never printed.
extension ImportRow: Redacted {}
extension ImportPlan: Redacted {}
