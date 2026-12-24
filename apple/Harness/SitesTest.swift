// The site rule: the core's (`sites.rs`), which `Sites` answers with, beside
// the one that was written in Swift (`SitesBefore`), whichever is built in.
// Both give the same site for every ordinary address; where they were made
// to differ (docs/SPEC.md 6.7 "Addresses") both answers are here.
import Foundation

enum SitesTest {
    static func run() {
        print("== sites: the core's rule and the Swift one")
        let same: [String] = [
            "", " ", ".", "github", "GitHub", "bank.com", "www.bank.com", "WWW.Bank.com", "https://www.Bank.com:443/login",
            "HTTPS://user@Login.Bank.com:8443/a?b", "https://me:pw@bank.com#x", "bank.com.", "login.bank.co.uk", "bank.co.uk",
            "co.uk", "beta.foreflight.com", "localhost", "localhost:3000", "http://intranet/x", "10.0.0.1", "10.0.0.1:8080",
            "10.0.0.01", "0x7f.1", "163", "256.1.1.1", "::1", "[::1]", "http://[::1]:8080/x", "2001:DB8::10", "fe80::1%eth0",
            "acme.okta.com", "okta.com", "www.okta.com", "s3.amazonaws.com", "a.s3.amazonaws.com", "me.github.io",
            "xn--bcher-kva.de", "bücher.de", "a_b.com", "-a.com", "not a site", "tax return", "android://hash==@com.bank.app/",
            "https://a.com/\u{301}x", "bank.\u{301}x.com", "ΟΔΟΣ.gr", "İ.com", "\u{FEFF}bank.com\u{200B}", "\tbank.com\r\n", "www.com", "wwwbank.com",
        ]
        var random = Seeded(state: 1)
        let labels = ["www", "WWW", "login", "Bank", "acme", "a", "x1", "xn--bcher-kva", "my-shop", "10", "bücher", "a_b"]
        let ends = ["com", "co.uk", "okta.com", "github.io", "de", "s3.amazonaws.com", "gov.au", "local", "zendesk.com", "app"]
        let before = ["", "https://", "HTTP://", "https://me@", "https://me:p%40w@", "me@", " ", "ftp://"]
        let after = ["", "/", "/login", ":443", ":8443/x?y=1", "?a=b@c", "#f", " ", "/a:b", ":"]
        var addresses = same
        for _ in 0..<20_000 {
            let n = 1 + Int.random(in: 0..<3, using: &random)
            // A name that is its own suffix keeps its "www." now: below.
            var host = (0..<n).map { _ in labels.randomElement(using: &random)! } + [ends.randomElement(using: &random)!]
            if host[0].lowercased() == "www", n < 3 { host[0] = "shop" }
            if host.dropLast().contains(where: { $0.lowercased() == "www" }) { host = host.filter { $0.lowercased() != "www" } }
            addresses.append(before.randomElement(using: &random)! + host.joined(separator: ".") + after.randomElement(using: &random)!)
        }
        var differ: [String] = []
        for a in addresses {
            let c = siteClean(address: a), l = siteLabels(host: c)
            let alike = bytes(c) == bytes(SitesBefore.clean(a))
                && siteLookup(address: a) == SitesBefore.lookupHost(a)
                && bytes(siteToStore(address: a)) == bytes(SitesBefore.withoutWww(SitesBefore.clean(a)))
                && bytes(siteWithoutWww(host: c)) == bytes(SitesBefore.withoutWww(c))
                && siteOfLogin(host: c) == (try? normalizeHost(host: c))
                && bytes(l.shown) == bytes(SitesBefore.shown(c)) && bytes(l.name) == bytes(SitesBefore.rootName(c))
                && bytes(l.key) == bytes(Sites.lower(SitesBefore.shown(c)))
            if !alike { differ.append(a) }
        }
        check(differ.isEmpty, "\(addresses.count) addresses: the same host, site and list names from both (\(differ.count) differ: \(differ.prefix(5)))")

        // Where they differ: the site by the core, then by the Swift there was.
        for (address, now, was) in [
            ("bank.com/login?next=https://evil.com/", "bank.com", "evil.com"),   // a scheme only before the path
            ("https://evil.com\\@bank.com", nil, "bank.com"),                    // a browser opens evil.com
        ] as [(String, String?, String?)] {
            check(siteLookup(address: address) == now && SitesBefore.lookupHost(address) == was, "\(address): \(now ?? "no site"), was \(was ?? "no site")")
        }
        for (address, now, was) in [("https://www.gov.uk/x", "www.gov.uk", "gov.uk"), ("www.acme.okta.com", "www.acme.okta.com", "acme.okta.com")] {
            check(siteToStore(address: address) == now && SitesBefore.withoutWww(SitesBefore.clean(address)) == was, "\(address) is saved as \(now), was \(was)")
        }
        check(siteOfLogin(host: "bank.com..") == "bank.com" && siteLookup(address: "bank.com..") == nil && siteLabels(host: "bank.com..").shown == "bank.com",
              "a login saved as \"bank.com..\" is bank.com's; a page there is not")
        let one = Entry(id: "1", host: "bank.com..", username: "ann", password: "pw", notes: "", quick: true, createdAt: 1, updatedAt: 1, deleted: false)
        check((EntryList.logins([one], site: "www.bank.com", username: "ann").count == 1) == RustCore.sites, "and the vault finds it there, by the core's rule")
        check(Sites.lookupHost("bank.com?u=https://evil.com") == (RustCore.sites ? "bank.com" : "evil.com"), "the apps answer by the rule built in (\(RustCore.sites ? "Rust" : "Swift"))")
    }

    private static func bytes(_ s: String) -> [UInt8] { Array(s.utf8) }

    private struct Seeded: RandomNumberGenerator {
        var state: UInt64
        mutating func next() -> UInt64 {
            state &+= 0x9E37_79B9_7F4A_7C15
            var z = state
            z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
            z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
            return z ^ (z >> 31)
        }
    }

    /// What one call costs, core and Swift: medians of 9 runs of 100,000.
    static func time() {
        let host = "login.foreflight.com", address = "https://www.Bank.com:443/login"
        func ns(_ f: () -> Void) -> Double {
            (0..<9).map { _ in
                let t = DispatchTime.now().uptimeNanoseconds
                for _ in 0..<100_000 { f() }
                return Double(DispatchTime.now().uptimeNanoseconds - t) / 100_000
            }.sorted()[4]
        }
        var n = 0
        for (name, new, old) in [
            ("clean", { n += siteClean(address: address).utf8.count }, { n += SitesBefore.clean(address).utf8.count }),
            ("lookupHost", { n += siteLookup(address: address)!.utf8.count }, { n += SitesBefore.lookupHost(address)!.utf8.count }),
            ("site", { n += siteToStore(address: address).utf8.count }, { n += SitesBefore.withoutWww(SitesBefore.clean(address)).utf8.count }),
            ("ofLogin", { n += siteOfLogin(host: host)!.utf8.count }, { n += (try! normalizeHost(host: host)).utf8.count }),
            ("shown, name and key, first time", { n += siteLabels(host: host).key.utf8.count },
             { let s = (try? normalizeHost(host: host)) ?? host; n += Sites.lower(s).utf8.count + Sites.fold(s).utf8.count }),
            ("shown, kept", { n += Sites.shown(host).utf8.count }, { n += SitesBefore.shown(host).utf8.count }),
            ("rootName, kept", { n += Sites.rootName(host).utf8.count }, { n += SitesBefore.rootName(host).utf8.count }),
        ] as [(String, () -> Void, () -> Void)] {
            print(String(format: "time %@: core %.0f ns, Swift %.0f ns", name, ns(new), ns(old)))
        }
        precondition(n > 0)
    }
}
