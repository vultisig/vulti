// Framing and message helpers for docs/APP-PROTOCOL.md (protocol v2).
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
    static func bodyLength(_ header: Data) throws -> Int {
        guard header.count == 4 else { throw ProtocolError.malformed("short header") }
        let b = [UInt8](header)
        let n = Int(b[0]) << 24 | Int(b[1]) << 16 | Int(b[2]) << 8 | Int(b[3])
        guard n <= maxFrame else { throw ProtocolError.frameTooLarge(n) }
        return n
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
        case .malformed(let s): return "Malformed message: \(s)"
        case .frameTooLarge(let n): return "Frame too large (\(n) bytes)"
        case .unexpected(let s): return "Unexpected: \(s)"
        case .remote(let s): return "Other device: \(s)"
        case .closed: return "Connection closed"
        case .timeout: return "Timed out"
        case .cancelled: return "Cancelled"
        case .denied: return "Denied"
        case .noHub: return "No other device found"
        case .mismatch(let s): return "Mismatch: \(s)"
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
