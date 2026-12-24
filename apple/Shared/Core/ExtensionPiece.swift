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

    /// The `code_piece` the sheet sends for `out`, a piece of a login of
    /// the home whose files are `main`: it carries that vault's mark, as
    /// every first message does (docs/APP-PROTOCOL.md "Sessions and asks, by
    /// vault"). Without it a device in both vaults gives the piece to the
    /// first home that knows this one.
    static func message(_ out: CodeOut, main: SharedContainer, back: Bool = false) -> JSON {
        var m = CodePieces.pieceMessage(id: out.id, host: out.host, username: out.username, totp: out.totp, back: back)
        if let mark = main.mainMark { m["mark"] = mark }
        return m
    }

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
        let messages = outs.map { message($0, main: main) }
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

    /// The same for a code field that waits (`out.back`): the piece goes
    /// with the ask to send the code back, each connection stays open, and
    /// the first answer (Send code or Deny on another device) is returned.
    /// `took`: one more device has the piece. Nil: none answered in time.
    static func ask(_ out: CodeOut, main: SharedContainer, secrets: SecretStore, timeout: Double = Tailcat.dialTimeout,
                    took: @escaping @Sendable () -> Void) async -> CodePieces.CodeBack? {
        guard Tailcat.isLinked || Iroh.isLinked, let identity = IdentityLoader.load(secrets) else { return nil }
        let targets = ScanRelay.targets(main: main, unlocked: nil)
        let pinned = ScanDial.peers(main, identity: identity)
        guard !targets.isEmpty, !pinned.isEmpty else { return nil }
        let node = TailcatNode(secrets: secrets, account: netAccount)
        defer { node.stop() }
        let m = message(out, main: main, back: true)
        // Not a task group: it would wait for every dial to end, and a device
        // that is away holds its dial for `timeout` while the code runs out.
        var made: AsyncStream<CodePieces.CodeBack?>.Continuation!
        let answers = AsyncStream<CodePieces.CodeBack?> { made = $0 }
        let answer = made!
        let tasks = targets.map { t in
            Task {
                guard let conn = try? await node.dial(t.address, port: Tailcat.syncPort, timeout: timeout) else {
                    answer.yield(nil)
                    return
                }
                answer.yield(await ScanDial.ask(m, over: conn, identity: identity, pinned: pinned, took: took))
            }
        }
        defer { for t in tasks { t.cancel() } }
        var declined: CodePieces.CodeBack?
        var left = tasks.count
        for await back in answers {
            left -= 1
            // A code ends the wait; a Deny stands only if no device sends one.
            if let back {
                if !back.declined { return back }
                declined = back
            }
            if left == 0 { break }
        }
        return declined
    }
}
