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

    /// The replies for `prefixes`. A prefix whose fetch fails
    /// is left out (nothing is known of it: Health says the check is
    /// incomplete, and it is asked for again); so is anything that is not
    /// five hex characters.
    static func ranges(_ prefixes: [String], fetch: @escaping Fetch) async -> [String: String] {
        let wanted = Array(Set(prefixes.filter(isPrefix))).sorted()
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
        p.count == 5 && p.allSatisfy { $0.isASCII && $0.isHexDigit }
    }

    /// The longest reply read: a real one is some 40 KB, and the core reads no more than this.
    static let maxReply = 1 << 20
    /// Seconds without a byte, and seconds for the whole reply.
    static let quiet: TimeInterval = 15, whole: TimeInterval = 60

    /// The real fetch: `GET https://api.pwnedpasswords.com/range/<prefix>`
    /// with `Add-Padding: true` (every reply is padded to a similar size, so
    /// its length says nothing). No cookies, no cache, nothing kept.
    static let hibp: Fetch = { prefix in
        guard isPrefix(prefix), let url = URL(string: "https://api.pwnedpasswords.com/range/\(prefix)") else {
            throw URLError(.badURL)
        }
        return try await get(url)
    }

    /// The body at `url`. Fails for anything but a whole 200 reply of at most
    /// `maxReply` bytes, and reads no further than that. No redirect is
    /// followed: the prefix goes to the one host it was meant for.
    static func get(_ url: URL) async throws -> String {
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalAndRemoteCacheData, timeoutInterval: quiet)
        req.setValue("true", forHTTPHeaderField: "Add-Padding")
        req.setValue("Vulti", forHTTPHeaderField: "User-Agent")
        let (bytes, response) = try await session.bytes(for: req, delegate: NoRedirect())
        // Whatever is left unread is not waited for.
        defer { bytes.task.cancel() }
        guard (response as? HTTPURLResponse)?.statusCode == 200, response.expectedContentLength <= Int64(maxReply) else {
            throw URLError(.badServerResponse)
        }
        var data = Data()
        for try await b in bytes {
            guard data.count < maxReply else { throw URLError(.dataLengthExceedsMaximum) }
            data.append(b)
        }
        guard let body = String(data: data, encoding: .utf8) else { throw URLError(.badServerResponse) }
        return body
    }

    private final class NoRedirect: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private static let session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.urlCache = nil
        c.httpCookieStorage = nil
        c.httpShouldSetCookies = false
        c.timeoutIntervalForResource = whole
        return URLSession(configuration: c)
    }()
}
