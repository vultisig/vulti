// The AutoFill code sheet sends this device's piece of a code itself
// (SPEC.md 6.23). On iPhone the app is asleep while another app is open,
// so a piece left for it (`SharedContainer.addCodesOut`) would wait for
// Vulti to open. The sheet dials each of the vault's other devices at its
// kept address (tailcat / iroh) and gives it the piece by a scan-only
// connection (`ScanDial`), proving it is this device with the identity the
// app copies to the shared keychain (`IdentityLoader.share`). Its own
// network identity is separate from the app's, so the two never clash.
import Foundation

enum ExtensionPiece {
    /// The sheet's network identity, in the shared keychain.
    static let netAccount = "autofill.net.identity"

    /// Each piece to each of the vault's other devices with a kept address,
    /// all at once. Returns how many devices took one.
    static func send(_ outs: [CodeOut], main: SharedContainer, secrets: SecretStore,
                     timeout: Double = Tailcat.dialTimeout) async -> Int {
        guard !outs.isEmpty, Tailcat.isLinked || Iroh.isLinked,
              let identity = IdentityLoader.load(secrets) else { return 0 }
        let targets = ScanRelay.targets(main: main, unlocked: nil)
        let pinned = ScanDial.peers(main, identity: identity)
        guard !targets.isEmpty, !pinned.isEmpty else { return 0 }
        let node = TailcatNode(secrets: secrets, account: netAccount)
        defer { node.stop() }
        let messages = outs.map { CodePieces.pieceMessage(id: $0.id, host: $0.host, username: $0.username, totp: $0.totp) }
        return await withTaskGroup(of: Bool.self) { group in
            for t in targets {
                group.addTask {
                    var took = false
                    for m in messages {
                        guard let conn = try? await node.dial(t.address, port: Tailcat.syncPort, timeout: timeout) else { break }
                        if await ScanDial.send(m, over: conn, identity: identity, pinned: pinned) { took = true }
                    }
                    return took
                }
            }
            var n = 0
            for await took in group where took { n += 1 }
            return n
        }
    }
}
