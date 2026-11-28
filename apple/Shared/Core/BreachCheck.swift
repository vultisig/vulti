// The optional breach check of password health (docs/SPEC.md "Breach
// check"): Have I Been Pwned's k-anonymity range API. Only the first five
// hex characters of a password's SHA-1 leave the device; the core matches
// the reply's suffixes (`passwordHealth`). Used by the unlocked app only:
// never while locked, never by Get or AutoFill.
import Foundation

enum BreachCheck {
    /// One range reply: the body for a prefix (lines `SUFFIX:COUNT`).
    typealias Fetch = @Sendable (String) async throws -> String

    /// At most this many requests at once.
    static let parallel = 4

    /// The replies for the prefixes not in `have`. A prefix whose fetch fails
    /// is left out quietly (it counts as not breached and is asked again
    /// next time); so is anything that is not five hex characters.
    static func ranges(_ prefixes: [String], have: [String: String] = [:], fetch: @escaping Fetch) async -> [String: String] {
        let wanted = Array(Set(prefixes.filter { have[$0] == nil && isPrefix($0) })).sorted()
        return await withTaskGroup(of: (String, String?).self) { group in
            var got: [String: String] = [:]
            var index = 0
            while index < min(parallel, wanted.count) {
                let p = wanted[index]
                index += 1
                group.addTask { (p, try? await fetch(p)) }
            }
            while let (p, body) = await group.next() {
                if let body { got[p] = body }
                if index < wanted.count, !Task.isCancelled {
                    let p = wanted[index]
                    index += 1
                    group.addTask { (p, try? await fetch(p)) }
                }
            }
            return got
        }
    }

    static func isPrefix(_ p: String) -> Bool {
        p.count == 5 && p.allSatisfy { $0.isHexDigit }
    }

    /// The real fetch: `GET https://api.pwnedpasswords.com/range/<prefix>`
    /// with `Add-Padding: true` (every reply is padded to a similar size, so
    /// its length says nothing). No cookies, no cache, nothing kept.
    static let hibp: Fetch = { prefix in
        guard isPrefix(prefix), let url = URL(string: "https://api.pwnedpasswords.com/range/\(prefix)") else {
            throw URLError(.badURL)
        }
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalAndRemoteCacheData, timeoutInterval: 15)
        req.setValue("true", forHTTPHeaderField: "Add-Padding")
        req.setValue("Vulti", forHTTPHeaderField: "User-Agent")
        let (data, response) = try await session.data(for: req)
        guard (response as? HTTPURLResponse)?.statusCode == 200, let body = String(data: data, encoding: .utf8) else {
            throw URLError(.badServerResponse)
        }
        return body
    }

    private static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.urlCache = nil
        c.httpCookieStorage = nil
        c.httpShouldSetCookies = false
        return URLSession(configuration: c)
    }()
}
