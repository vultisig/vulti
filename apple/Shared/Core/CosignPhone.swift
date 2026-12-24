// The phone's side of its watch as a co-signer (docs/APP-PROTOCOL.md "A
// watch and its phone"): keeps one session with the watch app while both
// are in front, and asks over it. No screen and no radio of its own, so the
// harness runs it too.
import CryptoKit
import Foundation

final class CosignPhone: @unchecked Sendable {
    let link: WatchLink
    private let identity: IdentityKeyProvider
    /// The files of the home in front: its roster copy keeps its co-signers
    /// (docs/APP-PROTOCOL.md "Sessions and asks, by vault").
    private var main: SharedContainer { lock.withLock { mainNow } }
    private var mainNow: SharedContainer
    private let radio: NearRadio
    private let name: String
    /// Holds the offers made to the watch; it never listens on a network.
    private let offers: HostServer
    private let lock = NSLock()
    private var session: (id: UInt8, ch: SecureChannel)?
    private var opening = false
    private var active = false
    /// The host of a run that adds a co-signer: the watch answers its offer here too.
    private weak var adding: HostServer?
    /// Its offer, until the watch answers: sent again whenever the watch app comes to the front.
    private var pendingOffer: String?
    /// The pieces last sent on the open session.
    private var sentPieces: Data?
    private var changeHook: (@Sendable () -> Void)?
    /// How long the watch has to answer an offer. More than an unlock waits:
    /// the first messages to a watch app that just opened are slow.
    var offerWait = 8.0

    init(link: WatchLink, identity: IdentityKeyProvider, main: SharedContainer, radio: NearRadio, name: String) throws {
        self.link = link; self.identity = identity; self.mainNow = main; self.radio = radio; self.name = name
        offers = try HostServer(bonjourName: nil, loopbackOnly: true, tailcat: nil)
        link.onStream { [weak self] s in
            guard let self else { return }
            // Answered, when a co-signer is being added: the offer is used up.
            self.lock.withLock { self.pendingOffer = nil }
            HostServer.serve(FramedConnection(stream: s), name: "watch", among: { [weak self] in
                guard let self else { return [] }
                return [self.offers] + (self.lock.withLock { self.adding }.map { [$0] } ?? [])
            })
        }
        link.onHere { [weak self] in self?.reached() }
    }

    /// Another home came to the front: its kept co-signers are the ones
    /// asked from now on. A session open with the other vault's co-signer
    /// ends, and one for this vault is offered if it has a co-signer.
    func use(_ main: SharedContainer) {
        let (same, old): (Bool, SecureChannel?) = lock.withLock {
            guard mainNow.dir != main.dir else { return (true, nil) }
            mainNow = main
            sentPieces = nil
            defer { session = nil }
            return (false, session?.ch)
        }
        guard !same else { return }
        old?.close()
        changed()
        connect()
    }

    /// A session opened or ended, or the watch stopped being a co-signer.
    func onChange(_ f: @escaping @Sendable () -> Void) { lock.withLock { changeHook = f } }

    /// The app is in front and the watch app can be reached (true), or not:
    /// then the session ends.
    func setActive(_ on: Bool) {
        let was = lock.withLock { () -> Bool in defer { active = on }; return active }
        if on { reached(); return }
        guard was else { return }
        lock.withLock { () -> SecureChannel? in defer { session = nil }; return session?.ch }?.close()
        link.closeAll()
    }

    private func reached() {
        if let text = lock.withLock({ pendingOffer }) { link.offer(text, from: name) } else { connect() }
    }

    /// The co-signer a session is open with.
    var connected: UInt8? { open()?.id }

    private func open() -> (id: UInt8, ch: SecureChannel)? {
        lock.withLock { session.flatMap { $0.ch.mailbox.failed == nil ? $0 : nil } }
    }

    /// Offers the watch a session, unless one is open or there is no co-signer.
    func connect() {
        // The home in front now: the session is with its vault's co-signer.
        let main = main
        let entries = CosignerBook.live(main.keptCosigners())
        guard !entries.isEmpty, open() == nil,
              lock.withLock({ active && !opening ? { opening = true; return true }() : false }) else { return }
        Task.detached { [self] in
            do {
                defer { lock.withLock { opening = false } }
                let offer = try offers.offer(.sync, identity: identity, allowedPeers: entries.map(\.pin))
                link.offer(offer.qr, from: name)
                let ch: SecureChannel
                do { ch = try await withTimeout(offerWait) { try await offer.accept() } } catch { offers.withdraw(offer); throw error }
                let peer = ch.session.peerIdentity()
                // Still for the home it was offered for.
                guard let id = entries.first(where: { $0.pin == peer })?.id,
                      lock.withLock({ active && mainNow.dir == main.dir }) else { ch.close(); return }
                lock.withLock { session = (id, ch); sentPieces = nil }
                Task.detached { [radio] in await NearCheck.answer(ch, radio: radio) }
                Task.detached { [weak self] in
                    let gone = try? await ch.next("cosign_left")
                    let left = gone != nil
                    if let gone { self?.left(id, in: main, marks: ((gone["marks"] as? [Any]) ?? []).prefix(8).compactMap { $0 as? String }
                                                + [gone["mark"] as? String].compactMap { $0 }) }
                    self?.changed()
                    if !left { self?.connectSoon() }
                }
                changed()
            } catch {
                Log.net("watch: no session: \(error)")
                connectSoon()
            }
        }
    }

    /// An offer was lost or answered too late, or the session ended: while
    /// both apps are in front another offer follows, with nothing for the user to do.
    private func connectSoon() {
        Task.detached { [weak self] in
            try? await Task.sleep(nanoseconds: 1_000_000_000)
            self?.connect()
        }
    }

    private func changed() { lock.withLock { changeHook }?() }

    /// It deleted its share by its own user's choice: no longer asked, here
    /// or (by the gossip) on the vault's other devices.
    /// The vault it left is the one its message names (`mark`): this
    /// device may have it for both of its vaults. With no mark, the only
    /// vault here it helped; with two, nothing is removed.
    private func left(_ id: UInt8, in main: SharedContainer, marks: [String]) {
        guard let pin = CosignerBook.live(main.keptCosigners()).first(where: { $0.id == id })?.pin else { return }
        let helped = main.homes.filter { h in CosignerBook.live(h.keptCosigners()).contains { Pin.same($0.pin, pin) } }
        let from: SharedContainer?
        if !marks.isEmpty { from = helped.first { h in h.mainMark.map(marks.contains) == true } }
        else { from = helped.count == 1 ? helped[0] : nil }
        guard let from, let its = CosignerBook.live(from.keptCosigners()).first(where: { Pin.same($0.pin, pin) })?.id else { return }
        from.keepCosigners(CosignerBook.removing(its, from: from.keptCosigners()))
    }

    /// Co-signer `id` was removed here: nothing more goes over its session.
    func removed(_ id: UInt8) {
        lock.withLock { () -> SecureChannel? in
            guard session?.id == id else { return nil }
            defer { session = nil }
            return session?.ch
        }?.close()
    }

    /// A vault was deleted here: with no co-signer left, the watch is not told "Ready" any more.
    func vaultDeleted() {
        if CosignerBook.live(main.keptCosigners()).isEmpty, let id = connected { removed(id) }
    }

    /// The co-signers worth asking about `stored`: on its key change.
    func candidates(_ stored: StoredVault) -> [CosignerEntry] {
        CosignerBook.live(main.keptCosigners()).filter { $0.epoch == stored.share.epoch() }
    }

    /// The open session, waited for until `deadline`.
    private func waited(until deadline: Date) async -> (id: UInt8, ch: SecureChannel)? {
        connect()
        while !Task.isCancelled {
            if let s = open() { return s }
            guard Date() < deadline, lock.withLock({ active }) else { return nil }
            try? await Task.sleep(nanoseconds: 50_000_000)
        }
        return nil
    }

    /// Unlock: the vault opened with the watch's partial, or nil once
    /// `Cosign.wait` is over (then the QR). `stored` may be the decoy vault:
    /// it is asked the same way.
    func unlock(_ stored: StoredVault) async -> (unlocked: UnlockedVault, cosigner: CosignerEntry, near: String)? {
        let all = candidates(stored), deadline = Date().addingTimeInterval(Cosign.wait)
        guard !all.isEmpty, let s = await waited(until: deadline), let entry = all.first(where: { $0.id == s.id }),
              let got = await CosignAsk.unlock([s], stored: stored, home: main.mainMark, wait: max(0.1, deadline.timeIntervalSinceNow)) else { return nil }
        return (got.unlocked, entry, got.near)
    }

    // MARK: 2FA codes

    /// Unlocked: the watch gets its piece of every code when they changed.
    /// `entries` with this device's own pieces are noted beside the roster
    /// too, for `code`: a locked Get gives a piece and not its entry's id.
    /// `of`: the files of the vault `unlocked` is (the home it was open
    /// in when this was asked). Another home may be in front by the time
    /// this runs: then nothing is noted and nothing sent, since the roster
    /// and the session are the other vault's by now.
    func sendPieces(_ unlocked: UnlockedVault, entries: [Entry], me: UInt8, of asked: SharedContainer? = nil,
                    vaultKey: Data? = nil) {
        let main = main
        if let asked, asked.dir != main.dir { return }
        guard !CosignerBook.live(main.keptCosigners()).isEmpty else { return }
        if let mine = try? unlocked.codePieces(entries: entries, me: me) {
            var ids: [String: String] = [:]
            for e in mine { if let t = e.totp, t.isPiece { ids[Self.pieceId(t)] = e.id } }
            if ids != main.rosterValue("cosign_codes") as? [String: String] {
                main.setRosterValue("cosign_codes", ids.isEmpty ? nil : ids)
            }
        }
        guard let s = open(), let m = try? CosignAsk.pieces(unlocked, entries: entries, id: s.id, mark: main.mainMark, vaultKey: vaultKey),
              lock.withLock({ mainNow.dir == main.dir }) else { return }
        let now = (try? JSONSerialization.data(withJSONObject: m, options: [.sortedKeys])).map { Data(SHA256.hash(data: $0)) }
        guard lock.withLock({ () -> Bool in defer { sentPieces = now }; return sentPieces != now }) else { return }
        do { try s.ch.send(m) } catch { lock.withLock { sentPieces = nil } }
    }

    /// Names one of this device's own pieces: a hash of a random value, which
    /// says nothing about the code or its site.
    static func pieceId(_ t: Totp) -> String {
        Wire.hex(Data(SHA256.hash(data: Data("vulti/cosign-piece/v1".utf8) + Data([t.piece]) + Data(t.secret.utf8))).prefix(16))
    }

    /// The co-signer that can be asked for the rest of this piece's code now: its name.
    func canGive(_ mine: Totp) -> String? {
        guard mine.isPiece, let s = open(),
              (main.rosterValue("cosign_codes") as? [String: String])?[Self.pieceId(mine)] != nil else { return nil }
        return main.keptCosigners().first { $0.id == s.id }?.name
    }

    /// The whole code of `mine` with the watch's piece, or nil in `Cosign.wait` seconds.
    func code(_ mine: Totp) async -> (totp: Totp, cosigner: String)? {
        // One home for the whole ask: the entry's id, the mark and the name are the same vault's.
        let main = main
        guard mine.isPiece, let id = (main.rosterValue("cosign_codes") as? [String: String])?[Self.pieceId(mine)],
              let s = open(), let got = await CosignAsk.code([s], entry: id, mine: mine, mark: main.mainMark) else { return nil }
        let name = main.keptCosigners().first { $0.id == got.cosigner }?.name ?? DeviceNames.fallback
        return (got.totp, name)
    }

    // MARK: adding

    /// While a run that adds a co-signer lasts (nil: over), the watch answers `server`'s offers too.
    func host(_ server: HostServer?) { lock.withLock { adding = server; pendingOffer = nil } }

    /// Send to the watch: `text` is what a QR would show. Now, and again
    /// whenever the watch app comes to the front, until it is answered.
    func sendOffer(_ text: String) {
        lock.withLock { pendingOffer = text }
        link.offer(text, from: name)
    }
}
