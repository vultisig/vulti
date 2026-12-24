// Framing and message helpers for docs/APP-PROTOCOL.md (protocol v3).
//
// Frame: 4-byte big-endian length, then that many bytes of UTF-8 JSON (one
// object), at most 1 MiB. Binary values are standard padded base64.
import Foundation

typealias JSON = [String: Any]

enum Wire {
    static let serviceType = "_vulti._tcp"
    static let maxFrame = 1 << 20

    /// Length prefix + JSON body.
    static func frame(_ object: JSON) throws -> Data {
        let body = try JSONSerialization.data(withJSONObject: object, options: [.withoutEscapingSlashes])
        guard body.count <= maxFrame else { throw ProtocolError.frameTooLarge(body.count) }
        var length = UInt32(body.count).bigEndian
        var out = Data(bytes: &length, count: 4)
        out.append(body)
        return out
    }

    /// Parses the 4-byte header; throws if the announced body is too large.
    /// `raw`: a raw sealed frame (the header's first byte is `rawMark`),
    /// whose body is the ciphertext itself and not JSON.
    static func bodyLength(_ header: Data) throws -> (n: Int, raw: Bool) {
        guard header.count == 4 else { throw ProtocolError.malformed("short header") }
        let b = [UInt8](header)
        let raw = b[0] == rawMark
        let n = (raw ? 0 : Int(b[0]) << 24) | Int(b[1]) << 16 | Int(b[2]) << 8 | Int(b[3])
        guard n <= maxFrame else { throw ProtocolError.frameTooLarge(n) }
        return (n, raw)
    }

    // MARK: raw sealed frames (docs/APP-PROTOCOL.md "Raw sealed frames")

    /// A JSON frame is at most 1 MiB, so the first byte of its length is
    /// always 0. This value there marks a raw sealed frame.
    static let rawMark: UInt8 = 1
    /// In `hello` and `finish`: this side reads raw sealed frames.
    static let rawKey = "raw"
    /// In a raw frame's inner JSON: the field its attachment is.
    static let attachedKey = "_att"

    /// In `hello` and `finish`: this side reads packed summaries and deltas
    /// (docs/APP-PROTOCOL.md "Packed summaries and deltas").
    static let packKey = "pack"

    /// A delta part at most (about; as `deltaPartsFor` counts it, before
    /// packing): small, so that a connection cut part way through a big
    /// sync still lands parts, which the next connection then leaves out.
    /// The receiver reconciles once a run of parts stops, not after each.
    static let deltaPart = 64 * 1024
    static func readsPacked(_ m: JSON) -> Bool { (m[packKey] as? NSNumber)?.intValue == 1 }

    /// In `hello` and `finish`: this side reads sketches (docs/APP-PROTOCOL.md
    /// "Sketches"). False only in tests, for a device from before sketches.
    static let sketchKey = "sketch"
    nonisolated(unsafe) static var sketches = true
    static var sketchFlag: Int { sketches ? 1 : 0 }
    static func readsSketches(_ m: JSON) -> Bool { sketches && (m[sketchKey] as? NSNumber)?.intValue == 1 }

    /// `inner` with its `summary` or `delta` packed (half the size: its ids,
    /// records and signatures as bytes, not hex), for a raw frame to a peer
    /// that reads them. What cannot be packed goes as it is.
    static func packed(_ inner: JSON) -> JSON {
        var m = inner
        if let s = inner["summary"] as? Data { m["summary"] = packSummary(summary: s) }
        if let d = inner["delta"] as? Data { m["delta"] = packDelta(delta: d) }
        return m
    }

    /// A received message with a packed `summary` or `delta` unpacked: the
    /// rest of the app only ever sees the JSON form.
    static func unpacked(_ inner: JSON) throws -> JSON {
        var m = inner
        for key in ["summary", "delta"] {
            guard let d = inner[key] as? Data, let first = d.first, first != UInt8(ascii: "{") else { continue }
            m[key] = try unpackSync(bytes: d)
        }
        return m
    }

    /// What a person is waiting on goes before everything else a channel has
    /// to send (docs/APP-PROTOCOL.md "Two queues"): a one-time code's or a
    /// CVV's piece and a member's ask for a code, and the ask to open the
    /// camera. Everything else is sync, and waits its turn behind them.
    static let priority: Set<String> = [
        "code_piece", "code_piece_ack", "code_piece_code", "code_ask", "code_give", "code_declined", "code_ask_end", "code_ask_done",
        "code_ask_fwd", "scan_ask", "scan_ask_end",
        "login_ask", "login_grant", "login_declined", "login_ask_end", "login_ask_done", "login_end",
    ]
    static func isPriority(_ m: JSON) -> Bool { priority.contains(m.t) }
    /// In an automatic-sync host's `offer`: a priority message waits for
    /// this guest, which then does not hold back to let the host connect first.
    static let nowKey = "now"

    /// A `hello` or `finish` whose sender reads raw sealed frames.
    static func readsRaw(_ m: JSON) -> Bool { (m[rawKey] as? NSNumber)?.intValue == 1 }

    /// Header + ciphertext.
    static func rawFrame(_ sealed: Data) throws -> Data {
        guard sealed.count <= maxFrame else { throw ProtocolError.frameTooLarge(sealed.count) }
        let n = sealed.count
        var out = Data([rawMark, UInt8(n >> 16 & 0xff), UInt8(n >> 8 & 0xff), UInt8(n & 0xff)])
        out.append(sealed)
        return out
    }

    /// What a raw frame seals: the inner JSON's length (4 bytes, big-endian),
    /// the inner JSON, then the attachment. The biggest `Data` field of
    /// `inner` goes as the attachment, as it is; any other goes as base64.
    static func rawPlain(_ inner: JSON) throws -> Data {
        var m = inner
        var attached: (key: String, data: Data)?
        for (k, v) in inner {
            guard let d = v as? Data else { continue }
            if let a = attached {
                if d.count > a.data.count { m[a.key] = b64(a.data); attached = (k, d) } else { m[k] = b64(d) }
            } else {
                attached = (k, d)
            }
        }
        if let a = attached { m[a.key] = nil; m[attachedKey] = a.key }
        let body = try json(m)
        var length = UInt32(body.count).bigEndian
        var out = Data(capacity: 4 + body.count + (attached?.data.count ?? 0))
        withUnsafeBytes(of: &length) { out.append(contentsOf: $0) }
        out.append(body)
        if let a = attached { out.append(a.data) }
        return out
    }

    /// The inner message of a raw frame, its attachment under the field it names.
    static func parseRawPlain(_ plain: Data) throws -> JSON {
        guard plain.count >= 4 else { throw ProtocolError.malformed("short raw frame") }
        let p = plain.startIndex
        let n = Int(plain[p]) << 24 | Int(plain[p + 1]) << 16 | Int(plain[p + 2]) << 8 | Int(plain[p + 3])
        guard n <= plain.count - 4 else { throw ProtocolError.malformed("bad raw frame") }
        var m = try parse(plain.subdata(in: p + 4 ..< p + 4 + n))
        if let key = m.removeValue(forKey: attachedKey) {
            guard let key = key as? String, key != "t", m[key] == nil else { throw ProtocolError.malformed("bad attachment") }
            m[key] = plain.subdata(in: p + 4 + n ..< plain.endIndex)
        }
        return m
    }

    /// `inner` for a peer that reads no raw frames: every `Data` field as base64.
    static func plainJSON(_ inner: JSON) -> JSON {
        inner.mapValues { ($0 as? Data).map(b64) ?? $0 }
    }

    static func parse(_ body: Data) throws -> JSON {
        guard let obj = try? JSONSerialization.jsonObject(with: body, options: []) as? JSON else {
            throw ProtocolError.malformed("frame is not a JSON object")
        }
        return obj
    }

    static func json(_ object: JSON) throws -> Data {
        try JSONSerialization.data(withJSONObject: object, options: [.withoutEscapingSlashes])
    }

    static func b64(_ data: Data) -> String { data.base64EncodedString() }

    static func hex(_ data: Data) -> String { data.map { String(format: "%02x", $0) }.joined() }

    static func random(_ count: Int) -> Data {
        var bytes = [UInt8](repeating: 0, count: count)
        let status = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
        precondition(status == errSecSuccess, "no system randomness")
        return Data(bytes)
    }

    /// `{"1":"<b64>",...}` <-> `[UInt8: Data]`
    static func idMap(_ map: [UInt8: Data]) -> [String: String] {
        Dictionary(uniqueKeysWithValues: map.map { (String($0.key), b64($0.value)) })
    }

    static func parseIdMap(_ value: Any?, field: String) throws -> [UInt8: Data] {
        guard let dict = value as? [String: Any] else { throw ProtocolError.malformed("missing \(field)") }
        var out: [UInt8: Data] = [:]
        for (k, v) in dict {
            guard let id = UInt8(k), let s = v as? String, let d = Data(base64Encoded: s) else {
                throw ProtocolError.malformed("bad \(field) entry \(k)")
            }
            out[id] = d
        }
        return out
    }
}

enum ProtocolError: Error, LocalizedError, Equatable {
    case malformed(String)
    case frameTooLarge(Int)
    case unexpected(String)
    case remote(String)
    case closed
    case timeout
    case cancelled
    case denied
    case noHub
    case mismatch(String)

    var errorDescription: String? {
        switch self {
        case .malformed(let s): return tr("Malformed message: {0}", s)
        case .frameTooLarge(let n): return tr("Frame too large ({0} bytes)", n)
        case .unexpected(let s): return tr("Unexpected: {0}", s)
        case .remote(let s): return tr("Other device: {0}", s)
        case .closed: return tr("Connection closed")
        case .timeout: return tr("Timed out")
        case .cancelled: return tr("Cancelled")
        case .denied: return tr("Denied")
        case .noHub: return tr("No other device found")
        case .mismatch(let s): return tr("Mismatch: {0}", s)
        }
    }
}

extension Dictionary where Key == String, Value == Any {
    var t: String { self["t"] as? String ?? "" }

    func string(_ key: String) throws -> String {
        guard let s = self[key] as? String else { throw ProtocolError.malformed("missing \(key) in \(t)") }
        return s
    }

    func bytes(_ key: String) throws -> Data {
        // A raw frame's attachment is the bytes themselves.
        if let d = self[key] as? Data { return d }
        guard let d = Data(base64Encoded: try string(key)) else {
            throw ProtocolError.malformed("bad base64 \(key) in \(t)")
        }
        return d
    }

    func int(_ key: String) throws -> Int {
        // JSONSerialization yields NSNumber; reject booleans and fractions.
        guard let n = self[key] as? NSNumber, CFGetTypeID(n) != CFBooleanGetTypeID(),
              n.doubleValue == Double(n.intValue) else {
            throw ProtocolError.malformed("missing \(key) in \(t)")
        }
        return n.intValue
    }

    func deviceId(_ key: String) throws -> UInt8 {
        let n = try int(key)
        guard (1...3).contains(n) else { throw ProtocolError.malformed("bad device id \(n)") }
        return UInt8(n)
    }

    func object(_ key: String) throws -> JSON {
        guard let o = self[key] as? JSON else { throw ProtocolError.malformed("missing \(key) in \(t)") }
        return o
    }
}
