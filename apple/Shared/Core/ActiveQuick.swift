// What the extensions look in (AutoFill, the share sheet, the Mac's
// AutoFill): the active vault's quick tier, and nothing else
// (docs/APP-PROTOCOL.md "Homes", "Outside the app"). The active vault is
// the one in front in the app. The device's other vault never shows in a
// list outside the app, is never saved to from there, and nothing a lookup
// there does touches its files.
import Foundation

struct ActiveQuick: Sendable {
    /// The active vault's colour: the sheet's colour.
    let colour: HomeColour
    let quick: QuickTier
    /// The active vault's files in the container the extensions read.
    let main: SharedContainer
    /// The mark of the active vault, as read when the sheet opened; nil: none.
    let mark: String?

    /// The home in front of `homes`. `tier` makes its quick tier.
    /// `front`: that home, when the caller has read it already (it is read once).
    init?(_ homes: Homes, front: Home? = nil, tier: (Home) -> QuickTier?) {
        // An extension over a root the app has not moved in reads nothing ("Open Vulti first").
        guard !homes.needsApp else { return nil }
        let h = front ?? homes.front
        guard let q = tier(h) else { return nil }
        colour = homes.colour(of: h)
        quick = q
        main = h.main
        mark = h.mark
    }

    /// The sheet belongs to the vault that was in front when it opened,
    /// taken once: the front is never read again after its user check, so
    /// what it shows is that vault's whatever came forward meanwhile. Only
    /// a vault deleted under it gives nothing: the sheet says so.
    struct NoLongerActive: LocalizedError {
        var errorDescription: String? { tr("This vault is no longer on this device. Close this and try again.") }
    }
    private func still<T>(_ found: T) throws -> T {
        guard main.gate?.gone != true else { throw NoLongerActive() }
        return found
    }

    func fill(site: String) async throws -> FillMatches? { try still(try await quick.fill(site: site)) }
    func find(site: String) async throws -> [FoundLogin]? { try still(try await quick.find(site: site)) }
    func passkeys(rpId: String, allow: [Data]) async throws -> [Passkey] { try still(try await quick.passkeys(rpId: rpId, allow: allow)) }
    func signIn(rpId: String, allow: [Data], site: String) async throws -> SignInChoices {
        try still(try await quick.signIn(rpId: rpId, allow: allow, site: site))
    }

    /// A found login was filled: noted for Recent, and `page` (the site it
    /// was filled on) joins its alternate sites.
    func used(_ c: FoundLogin, page: String? = nil) async {
        guard main.gate?.gone != true else { return }
        await quick.used(site: c.site, username: c.username)
        if let page { await quick.usedOn(site: c.site, username: c.username, page: page) }
    }
}
