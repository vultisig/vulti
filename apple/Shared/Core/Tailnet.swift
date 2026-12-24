// Reaching the vault's other devices over Tailscale (docs/APP-PROTOCOL.md
// "Over Tailscale"). Bonjour does not cross a tailnet, so each device
// tells the other its Tailscale addresses during an unlock, keeps theirs
// with the vault, and a host listens on one fixed port. A guest that finds
// nothing over Bonjour tries the scanned device's last known addresses.
// Nothing changes for a device without Tailscale.
import Foundation
import Network

enum Tailnet {
    /// Where an app's host listens when the port is free.
    static let port: UInt16 = 47823
    /// At most this many addresses are sent or kept per device.
    static let maxAddresses = 4
    /// Tests only: what `addresses()` returns instead of the real ones.
    nonisolated(unsafe) static var testAddresses: [String]?

    /// This device's Tailscale addresses: on a tunnel interface, IPv4 in
    /// 100.64.0.0/10 or IPv6 in fd7a:115c:a1e0::/48. Empty without Tailscale.
    static func addresses() -> [String] {
        if let t = testAddresses { return t }
        var out: [String] = []
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0, let first = head else { return [] }
        defer { freeifaddrs(head) }
        for p in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let ifa = p.pointee
            guard let sa = ifa.ifa_addr, (ifa.ifa_flags & UInt32(IFF_UP)) != 0 else { continue }
            let name = String(cString: ifa.ifa_name)
            guard name.hasPrefix("utun") || name.hasPrefix("tun") else { continue }
            let family = Int32(sa.pointee.sa_family)
            guard family == AF_INET || family == AF_INET6 else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            let len = socklen_t(family == AF_INET ? MemoryLayout<sockaddr_in>.size : MemoryLayout<sockaddr_in6>.size)
            guard getnameinfo(sa, len, &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 else { continue }
            let s = String(cString: host)
            if isTailnet(s), !out.contains(s) { out.append(s) }
        }
        return Array(out.prefix(maxAddresses))
    }

    /// A Tailscale address, as text: only these are sent, kept or tried.
    static func isTailnet(_ s: String) -> Bool {
        if let v4 = IPv4Address(s) {
            let b = [UInt8](v4.rawValue)
            return b[0] == 100 && (b[1] & 0xC0) == 64
        }
        if let v6 = IPv6Address(s) {
            let b = [UInt8](v6.rawValue)
            return b.prefix(6) == [0xfd, 0x7a, 0x11, 0x5c, 0xa1, 0xe0]
        }
        return false
    }

    /// Received addresses: Tailscale ones only, at most `maxAddresses`.
    static func parse(_ any: Any?) -> [String] {
        guard let a = any as? [Any] else { return [] }
        var out: [String] = []
        for case let s as String in a where isTailnet(s) && !out.contains(s) { out.append(s) }
        return Array(out.prefix(maxAddresses))
    }

    /// Where to try a device at `addresses`, named `name`.
    static func hosts(_ addresses: [String], name: String) -> [(name: String, endpoint: NWEndpoint)] {
        addresses.filter(isTailnet).map {
            (name, NWEndpoint.hostPort(host: NWEndpoint.Host($0), port: NWEndpoint.Port(rawValue: port)!))
        }
    }
}

/// Tailscale addresses the other devices sent, by id. Kept inside the
/// vault's slot, like `NameBook`.
final class AddressBook: @unchecked Sendable {
    private let lock = NSLock()
    private var addrs: [UInt8: [String]]
    init(_ addrs: [UInt8: [String]] = [:]) { self.addrs = addrs }
    var all: [UInt8: [String]] { lock.withLock { addrs } }
    subscript(id: UInt8) -> [String] { lock.withLock { addrs[id] ?? [] } }
    /// True if they changed. An empty list keeps what was known: a device
    /// with Tailscale off for a moment still has its address.
    func set(_ a: [String], for id: UInt8) -> Bool {
        lock.withLock {
            guard !a.isEmpty, addrs[id] != a else { return false }
            addrs[id] = a
            return true
        }
    }

    func json() -> [String: [String]] { Dictionary(uniqueKeysWithValues: all.map { (String($0.key), $0.value) }) }

    static func parse(_ any: Any?) -> AddressBook {
        guard let d = any as? [String: Any] else { return AddressBook() }
        var out: [UInt8: [String]] = [:]
        for (k, v) in d {
            guard let id = UInt8(k), (1...3).contains(id) else { continue }
            let a = Tailnet.parse(v)
            if !a.isEmpty { out[id] = a }
        }
        return AddressBook(out)
    }
}
