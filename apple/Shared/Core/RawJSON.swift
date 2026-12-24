// One member of a JSON object, found as bytes: neither the value nor what
// is beside it becomes a String or a number. The helpers (vulti-mcp,
// vulti-native-host) relay messages with passwords in them and need only a
// word of each; and a JSON-RPC id goes back exactly as it was sent, however
// long or large the number is (docs/SPEC.md 6.22).
import Foundation

enum RawJSON {
    /// Where the value of the object's member `key` is in `bytes`. nil: no
    /// such member, or the text is not one JSON object. A key given twice:
    /// the last one. `cut`: the text may end early (the start of a message
    /// that is too long); a member that is there whole is then found.
    static func member(_ key: String, in bytes: UnsafeRawBufferPointer, cut: Bool = false) -> Range<Int>? {
        let all = Scanner(b: bytes)
        var p = all, found: Range<Int>?
        let whole = p.object { name, value in if all.isKey(name, key) { found = value } }
        return whole || cut ? found : nil
    }

    /// The same, in a Data.
    static func member(_ key: String, in data: Data, cut: Bool = false) -> Data? {
        data.withUnsafeBytes { raw in member(key, in: raw, cut: cut).map { Data(raw[$0]) } }
    }

    /// The text of a member that is a string. nil: not there, or something else.
    static func string(_ key: String, in bytes: UnsafeRawBufferPointer) -> String? {
        member(key, in: bytes).flatMap { Scanner(b: bytes).text($0) }
    }

    /// A JSON-RPC request's id as it was sent. nil: a notification (no id, or null).
    static func requestId(_ bytes: UnsafeRawBufferPointer, cut: Bool = false) -> Range<Int>? {
        guard let r = member("id", in: bytes, cut: cut), !bytes[r].elementsEqual("null".utf8),
              String(bytes: bytes[r], encoding: .utf8) != nil else { return nil }
        return r
    }

    /// RFC 8259, over bytes. Arrays and objects nest without recursion.
    private struct Scanner {
        let b: UnsafeRawBufferPointer
        var i = 0

        init(b: UnsafeRawBufferPointer) { self.b = b }

        /// Reads one object and nothing after it; `each` gets every member of
        /// it (not of the objects inside). False where the text is not JSON.
        mutating func object(_ each: (Range<Int>, Range<Int>) -> Void) -> Bool {
            space()
            guard take("{") else { return false }
            space()
            if !take("}") {
                while true {
                    space()
                    let name = i
                    guard string() else { return false }
                    let named = name..<i
                    space()
                    guard take(":") else { return false }
                    space()
                    let from = i
                    guard value() else { return false }
                    let to = i
                    space()
                    // A number at the end of a cut text may go on: only what is followed counts.
                    if take(",") { each(named, from..<to); continue }
                    guard take("}") else { return false }
                    each(named, from..<to)
                    break
                }
            }
            space()
            return i == b.count
        }

        /// Whether the string at `r` (with its quotes) is `key`, escapes read.
        func isKey(_ r: Range<Int>, _ key: String) -> Bool {
            let inside = b[(r.lowerBound + 1)..<(r.upperBound - 1)]
            if !inside.contains(UInt8(ascii: "\\")) { return inside.elementsEqual(key.utf8) }
            // Each character of the key as \uXXXX is the longest it can be.
            return inside.count <= key.utf8.count * 6 && text(r) == key
        }

        func text(_ r: Range<Int>) -> String? {
            guard b[r.lowerBound] == UInt8(ascii: "\"") else { return nil }
            return (try? JSONSerialization.jsonObject(with: Data(b[r]), options: .fragmentsAllowed)) as? String
        }

        private mutating func space() {
            while i < b.count, b[i] == 0x20 || b[i] == 0x0A || b[i] == 0x0D || b[i] == 0x09 { i += 1 }
        }

        private mutating func take(_ c: Unicode.Scalar) -> Bool {
            guard i < b.count, b[i] == UInt8(ascii: c) else { return false }
            i += 1
            return true
        }

        private mutating func word(_ w: StaticString) -> Bool {
            let n = w.utf8CodeUnitCount
            guard b.count - i >= n, memcmp(b.baseAddress! + i, w.utf8Start, n) == 0 else { return false }
            i += n
            return true
        }

        private mutating func string() -> Bool {
            guard take("\"") else { return false }
            while i < b.count {
                let c = b[i]
                i += 1
                if c == UInt8(ascii: "\"") { return true }
                if c < 0x20 { return false }
                guard c == UInt8(ascii: "\\") else { continue }
                guard i < b.count else { return false }
                let e = b[i]
                i += 1
                if e == UInt8(ascii: "u") {
                    for _ in 0..<4 {
                        guard i < b.count, isxdigit(Int32(b[i])) != 0, b[i] < 0x80 else { return false }
                        i += 1
                    }
                } else if !"\"\\/bfnrt".utf8.contains(e) {
                    return false
                }
            }
            return false
        }

        private mutating func digits() -> Bool {
            let from = i
            while i < b.count, (0x30...0x39).contains(b[i]) { i += 1 }
            return i > from
        }

        private mutating func number() -> Bool {
            _ = take("-")
            if !take("0") { guard digits() else { return false } }
            if take(".") { guard digits() else { return false } }
            if take("e") || take("E") {
                if !take("+") { _ = take("-") }
                guard digits() else { return false }
            }
            return true
        }

        private mutating func value() -> Bool {
            var open: [UInt8] = []
            while true {
                space()
                guard i < b.count, open.count < 512 else { return false }
                switch b[i] {
                case UInt8(ascii: "{"):
                    i += 1; space()
                    if !take("}") {
                        open.append(UInt8(ascii: "}"))
                        guard name() else { return false }
                        continue
                    }
                case UInt8(ascii: "["):
                    i += 1; space()
                    if !take("]") { open.append(UInt8(ascii: "]")); continue }
                case UInt8(ascii: "\""): guard string() else { return false }
                case UInt8(ascii: "t"): guard word("true") else { return false }
                case UInt8(ascii: "f"): guard word("false") else { return false }
                case UInt8(ascii: "n"): guard word("null") else { return false }
                default: guard number() else { return false }
                }
                // A value has ended: close what ends with it, or go on to the next one.
                while true {
                    guard let end = open.last else { return true }
                    space()
                    guard i < b.count else { return false }
                    let c = b[i]
                    i += 1
                    if c == end { open.removeLast(); continue }
                    guard c == UInt8(ascii: ",") else { return false }
                    if end == UInt8(ascii: "}") { guard name() else { return false } }
                    break
                }
            }
        }

        /// A member's name and its colon.
        private mutating func name() -> Bool {
            space()
            guard string() else { return false }
            space()
            return take(":")
        }
    }
}
