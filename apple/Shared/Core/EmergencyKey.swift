// The emergency key (docs/APP-PROTOCOL.md "The emergency key"): a fourth
// key share, id 4, kept offline as a QR under a passphrase or as a
// picture with no passphrase (PictureCodec.swift). Export needs
// every device of the vault (three, or two in a two-device vault): they
// reshare to their ids and 4, so the previous
// key (if any) stops working everywhere. With the key, one device opens the
// vault on its own and can add new devices. UI-free, like setup.
import CoreGraphics
import Foundation

enum EmergencyError: Error, LocalizedError, Equatable {
    case wrongPassphrase
    /// Replaced by a later export or by Add device, or another vault's key.
    case replaced
    /// The second QR was scanned by the device that scanned the first.
    case sameDevice
    /// The passphrase is the vault's name, or too short.
    case passphrase(String)
    /// The chosen image holds no key (or is not an image).
    case noKeyInPicture
    /// The check of a two-device key: the key read back is not this vault's.
    case notThisVault
    /// The picture chosen for the key can't hold it through a print (too
    /// dark, or fine repeating lines): pick another, or one from the gallery.
    case pictureCantHold
    var errorDescription: String? {
        switch self {
        case .pictureCantHold: return tr("This picture can't hold the key. Try another, or pick one below")
        case .wrongPassphrase: return tr("Wrong passphrase")
        case .replaced: return tr("This key no longer opens the vault")
        case .sameDevice: return tr("Scan with your third device")
        case .notThisVault: return tr("That isn't this vault's key")
        case .passphrase(let why): return why
        case .noKeyInPicture: return tr("This picture doesn't open a vault")
        }
    }
}

/// What Export emergency key makes: a QR under a passphrase, or a picture.
enum EmergencyForm: Equatable, Sendable, Redacted {
    case qr(passphrase: String)
    case picture
}

/// The key just exported, in the form asked for.
enum EmergencyExport {
    case qr(String)
    /// The hidden picture key: the user picks or uploads the picture it
    /// goes in next (docs/APP-UI.md "Export emergency key").
    case picture(HiddenPicture)

    /// The key as the host hands it to the devices that took part, in its
    /// `done` (docs/APP-PROTOCOL.md "Exporting"), so they show it too. A
    /// picture key goes beside it, as `picture_key`: nil here.
    var wire: JSON? {
        switch self {
        case .qr(let text): return ["qr": text]
        case .picture: return nil
        }
    }

    /// The key in a host's `done`; nil from a host that sends none (a
    /// picture key, which comes as `picture_key`, or an older host's drawn
    /// picture).
    init?(wire: Any?) throws {
        guard let k = wire as? JSON else {
            if wire == nil { return nil }
            throw ProtocolError.malformed("key")
        }
        if let text = k["qr"] as? String, isEmergencyKey(text: text) {
            self = .qr(text)
        } else if k["picture"] != nil {
            return nil
        } else {
            throw ProtocolError.malformed("key")
        }
    }
}

enum EmergencyKeys {
    static var minLength: Int { Int(minPassphraseLength()) }

    /// Why `passphrase` cannot protect the key of the vault `name`, or nil.
    static func problem(_ passphrase: String, name: String) -> String? {
        if passphrase.trimmingCharacters(in: .whitespacesAndNewlines).count < minLength {
            return trn(minLength, "At least {0} characters")
        }
        if let a = try? normalizeVaultName(name: passphrase), let b = try? normalizeVaultName(name: name), a == b {
            return tr("Use something other than the vault's name")
        }
        return nil
    }

    /// The QR text a real export shows, or in the decoy vault the same kind
    /// of text holding a share of nothing.
    static func seal(_ share: KeyShare?, decoyEpoch: UInt32, passphrase: String,
                     name: String) throws -> String {
        if let why = problem(passphrase, name: name) { throw EmergencyError.passphrase(why) }
        if let share { return try sealEmergencyKey(share: share, passphrase: passphrase, vaultName: name) }
        return try decoyEmergencyKey(epoch: decoyEpoch, passphrase: passphrase, vaultName: name)
    }

    /// A one-device vault's code: share 4 and share 5 sealed under the
    /// picture's key (`spare`), so the code and the picture restore with no
    /// device; in the decoy vault, a code of the same length holding nothing.
    static func sealCode(_ share: KeyShare?, spare: Data?, decoyEpoch: UInt32, passphrase: String,
                         name: String) throws -> String {
        if let why = problem(passphrase, name: name) { throw EmergencyError.passphrase(why) }
        if let share, let spare {
            return try sealEmergencyCode(share: share, spare: spare, passphrase: passphrase, vaultName: name)
        }
        return try decoyEmergencyCode(epoch: decoyEpoch, passphrase: passphrase, vaultName: name)
    }

    /// What the decoy vault sends where a real export sends a sealed share:
    /// random bytes of the same length.
    static func decoySealed() -> Data {
        emergencyDecoySealed()
    }

    /// The key in a picture the user chose (any image file), with no
    /// passphrase. One message for every image that holds no key.
    static func open(picture data: Data) throws -> EmergencyKey {
        guard let px = PictureCodec.rgba(from: data) else { throw EmergencyError.noKeyInPicture }
        do { return try EmergencyKey.fromPicture(rgba: px.rgba, width: UInt32(px.width), height: UInt32(px.height)) }
        catch { throw EmergencyError.noKeyInPicture }
    }

    /// Step 1 of recovering: the passphrase opens the key, before any
    /// device key is used.
    static func open(_ text: String, passphrase: String) throws -> EmergencyKey {
        do { return try EmergencyKey.open(text: text, passphrase: passphrase) } catch VultiError.Other {
            throw EmergencyError.wrongPassphrase
        }
    }

    /// Step 3 and 4: the key's share for the vault found for the typed name
    /// (real or decoy), and that vault unlocked with it and this device's
    /// share, here alone.
    static func unlock(_ stored: StoredVault, with key: EmergencyKey) throws -> (UnlockedVault, KeyShare) {
        let emergency: KeyShare
        do { emergency = try key.shareFor(own: stored.share) } catch VultiError.StaleShare {
            throw EmergencyError.replaced
        }
        let challenge = try stored.vault.unlockChallenge()
        let unlocked = try stored.vault.unlock(publicShares: try stored.share.publicShares(),
                                               partials: [try stored.share.partialUnlock(challenge: challenge),
                                                          try emergency.partialUnlock(challenge: challenge)])
        return (unlocked, emergency)
    }
}

/// What reading back a two-device key found (docs/APP-PROTOCOL.md "Setup
/// with two devices", the check).
struct EmergencyCheck: @unchecked Sendable {
    /// The host's share the key must open the vault with; nil in the decoy
    /// vault, whose key holds a share of nothing.
    let share: KeyShare?
    /// The decoy vault: the epoch of the key it showed.
    let decoyEpoch: UInt32
    /// The decoy vault: the picture key it showed, which seals nothing.
    var decoyPicture: HiddenPicture? = nil

    /// Throws `notThisVault` unless `key` is the key just made. In the
    /// decoy vault a code at the epoch shown, or the picture key shown,
    /// passes, so the screens match.
    func verify(_ key: EmergencyKey) throws {
        if let share {
            do { _ = try key.shareFor(own: share) } catch VultiError.StaleShare { throw EmergencyError.notThisVault }
        } else if key.isHidden() {
            guard let decoyPicture, key.isKeyOf(picture: decoyPicture) else { throw EmergencyError.notThisVault }
        } else if key.epoch() != decoyEpoch {
            throw EmergencyError.notThisVault
        }
    }
}

/// The key an export made, and how to check it.
struct EmergencyMade: @unchecked Sendable, Redacted {
    let key: EmergencyExport
    /// A two-device vault's host: its run ends with the check.
    let check: EmergencyCheck?
    /// A picture key: the live link to the other devices that took part
    /// ("The picture on every device"), open until this device's key
    /// screens end (`PictureKeyLink.end`).
    var link: PictureKeyLink? = nil
    /// A two-device vault's guest: the check its run ends with if the
    /// picture is made here.
    var checkIfMade: EmergencyCheck? = nil
    /// The vault, opened here at the run's end (docs/APP-PROTOCOL.md
    /// "Ending unlocked"): Done goes to it. Nil: left locked.
    var opened: Reopened? = nil
    /// The host's: the device that did not say it saved its new share after
    /// the commit, by name; both guests, in id order: "<a> and <b>"
    /// (`notConfirmedSeveral`). The key stands, and this device holds its
    /// new share; those may still hold the old one.
    var notConfirmed: String? = nil
    var notConfirmedSeveral = false

    /// `names` as one subject: "<a>", or "<a> and <b>".
    static func namedTogether(_ names: [String]) -> String {
        names.dropFirst().reduce(names.first.map(DeviceNames.display) ?? "") { tr("{0} and {1}", $0, DeviceNames.display($1)) }
    }

    /// The line the key's screen adds for `notConfirmed`. A picture is a
    /// key, a QR a code; two devices are "them". The same on every platform.
    static func notConfirmedLine(_ device: String, picture: Bool, several: Bool = false) -> String {
        let device = DeviceNames.display(device)
        if picture {
            return several ? tr("{0} did not confirm the new key. Bring them back with Add device", device)
                : tr("{0} did not confirm the new key. Bring it back with Add device", device)
        }
        return several ? tr("{0} did not confirm the new code. Bring them back with Add device", device)
            : tr("{0} did not confirm the new code. Bring it back with Add device", device)
    }
    var notConfirmedLine: String? {
        notConfirmed.map { device in
            if case .picture = key { return Self.notConfirmedLine(device, picture: true, several: notConfirmedSeveral) }
            return Self.notConfirmedLine(device, picture: false, several: notConfirmedSeveral)
        }
    }
}

/// A finished picture key another device made and sent (`picture`), whole
/// and checked against this device's `K`. Live only: held in memory, never
/// written to a file except by Save to Files or the share sheet.
struct ReceivedPicture: @unchecked Sendable {
    let by: String
    let n: Int
    /// The PNG exactly as the maker's Save to Files writes it.
    let png: Data
    let image: CGImage
}

/// The picture key's live link between the devices of an export or a
/// two-device setup (docs/APP-PROTOCOL.md "The picture on every device"):
/// it holds this device's picture key `K` in memory, passes on
/// `picture_made`, `picture` and `key_checked`, and drops `K` when the key
/// screens end or (a guest) the connection closes. The host's links are
/// star-shaped: it passes each guest's message on to every other guest.
/// `K` and a received picture are never saved; a send that fails is
/// ignored.
final class PictureKeyLink: @unchecked Sendable {
    enum Event: Equatable, Sendable {
        /// `picture_made` from another device. `dropped`: this device had
        /// made no picture and was hiding none, so it dropped `K` and
        /// leaves the picture choice for "Picture key made on <by>".
        case made(by: String, dropped: Bool)
        /// The picture `n` made on `by` arrived whole and is a picture of
        /// this device's `K`: it is `received`, shown as this device's key.
        case picture(by: String, n: Int)
        /// Picture `n` from `by` was dropped: a piece skipped or repeated a
        /// `seq`, it grew too large, or it is not a picture of `K`.
        case pictureDropped(by: String, n: Int)
        /// `key_checked` from another device: the flag is cleared here.
        case checked(by: String)
        /// A guest's connection to the host closed: `K` is dropped. `made`:
        /// a picture was made here (it stays on screen); otherwise "No
        /// picture was made here".
        case closed(made: Bool)
        /// Every device has picture `n` (`picture_everywhere`, or the
        /// host's own count): `settled` may have changed.
        case everywhere(n: Int)
    }

    /// What the screens say (docs/APP-UI.md "Export emergency key").
    enum Copy {
        static func madeOn(_ by: String) -> String { tr("Picture key made on {0}", by) }
        static var receiving: String { tr("Receiving the picture") }
        /// Under a picture key another device made and sent.
        static func shownFrom(_ by: String) -> String { tr("Made on {0}", by) }
        static func checkedOn(_ by: String) -> String { tr("Checked on {0}", by) }
        static var noPicture: String { tr("No picture was made here") }
        static func makeItOn(host: String, setup: Bool) -> String {
            setup ? tr("Make it on your other device") : tr("Make it on {0}, or export the emergency key again", host)
        }
    }

    let isHost: Bool
    /// This device's name, sent as `by`.
    let name: String
    /// A guest: the host's name ("Make it on <host>").
    let hostName: String
    /// A two-device setup rather than an export.
    let setup: Bool
    /// Clears this device's "key not checked" flag on `key_checked`.
    var clearFlag: (@Sendable () -> Void)? {
        get { lock.withLock { _clearFlag } }
        set { lock.withLock { _clearFlag = newValue } }
    }

    private let lock = NSLock()
    private var _clearFlag: (@Sendable () -> Void)?
    private var channels: [SecureChannel]
    private var readers: [Task<Void, Never>] = []
    private var _key: HiddenPicture?
    private var madeHere = false
    private var hiding = 0
    private var sentMade = false
    private var ended = false
    private var _closed = false
    private var _madeOn: String?
    private var _checkedOn: String?
    private var pending: [Event] = []
    private var handler: (@Sendable (Event) -> Void)?
    // Sending the pictures made here: the last `n`, and the sends in order.
    private var sentN = 0
    private var sending: Task<Void, Never>?
    // Receiving one: `K` kept only to check what arrives, the picture being
    // put together, the highest `n` whole so far and the last one dropped.
    private var checkKey: HiddenPicture?
    private var incoming: (n: Int, next: Int, data: Data)?
    private var wholeN = 0
    private var droppedN = 0
    private var _received: ReceivedPicture?
    // Every device has it: the highest `n` all have; the host's count of
    // each guest's `picture_got`, the guests that made their own, and the
    // highest `n` begun from the device it follows.
    private var everywhereN = 0
    private var gotBy: [ObjectIdentifier: Int] = [:]
    private var makers: Set<ObjectIdentifier> = []
    private var pendingN = 0

    /// The largest piece of a picture, before base64 (its frame stays well
    /// under `Wire.maxFrame`).
    static let pieceSize = 262_144
    /// A picture growing past this is dropped.
    static let maxPicture = 16 << 20

    /// The host's link, to every guest.
    convenience init(host guests: [SecureChannel], key: HiddenPicture, name: String, setup: Bool = false) {
        self.init(isHost: true, channels: guests, key: key, name: name, hostName: name, setup: setup)
    }

    /// A guest's link, to the host.
    convenience init(guest ch: SecureChannel, key: HiddenPicture, name: String, hostName: String, setup: Bool = false) {
        self.init(isHost: false, channels: [ch], key: key, name: name, hostName: hostName, setup: setup)
    }

    private init(isHost: Bool, channels: [SecureChannel], key: HiddenPicture, name: String, hostName: String, setup: Bool) {
        self.isHost = isHost
        self.channels = channels
        self._key = key
        self.name = name
        self.hostName = hostName
        self.setup = setup
        let tasks = channels.map { ch in
            Task.detached { [weak self] in
                while true {
                    let m: JSON
                    do { m = try await ch.next { ["picture_made", "picture", "key_checked", "picture_got", "picture_everywhere"].contains($0.t) } } catch {
                        self?.lost(ch)
                        return
                    }
                    guard let self else { return }
                    self.received(m, from: ch)
                }
            }
        }
        lock.withLock { readers = tasks }
    }

    /// `K`, while this device holds it.
    var key: HiddenPicture? { lock.withLock { _key } }
    /// The device that made a picture first, when this device dropped `K` for it.
    var madeOn: String? { lock.withLock { _madeOn } }
    /// The device whose check passed, from its `key_checked`.
    var checkedOn: String? { lock.withLock { _checkedOn } }
    /// A guest's connection closed.
    var closed: Bool { lock.withLock { _closed } }
    /// A picture was made here.
    var madeAPicture: Bool { lock.withLock { madeHere } }
    /// The latest picture another device sent, whole and checked.
    var received: ReceivedPicture? { lock.withLock { _received } }
    /// This device may leave its key screens (Done, Check key): every
    /// device has the picture shown here (`picture_everywhere` with its
    /// `n`), or the connections are closed. Leaving closes the connections
    /// a picture is still going over.
    var settled: Bool {
        lock.withLock {
            let mine = madeHere ? sentN : (_received?.n ?? 0)
            return _closed || channels.isEmpty || (mine > 0 && everywhereN >= mine)
        }
    }

    /// Events from here on; those that came before are handed over first.
    func attach(_ h: @escaping @Sendable (Event) -> Void) {
        let early: [Event] = lock.withLock {
            guard !ended else { return [] }
            handler = h
            defer { pending = [] }
            return pending
        }
        early.forEach(h)
    }

    /// Hiding `K` in a picture starts: `K`, or nil if it was dropped. While
    /// hiding, a `picture_made` from elsewhere does not drop it.
    func beginHiding() -> HiddenPicture? {
        lock.withLock {
            guard let k = _key, !ended else { return nil }
            hiding += 1
            return k
        }
    }

    /// Hiding ended: `made` if a picture came of it, `png` that picture as
    /// Save to Files writes it. The first picture made here sends
    /// `picture_made` (`hide` returned); then each picture made here goes
    /// to the others as `picture`, `n` counting up. False if the picture no
    /// longer counts: the key screens ended, or the connection closed, while
    /// it was made.
    @discardableResult func endHiding(made: Bool, png: Data? = nil) -> Bool {
        let (counts, send, n): (Bool, Bool, Int) = lock.withLock {
            hiding = max(0, hiding - 1)
            guard made, !ended, _key != nil else { return (false, false, 0) }
            madeHere = true
            if png != nil { sentN += 1 }
            guard !sentMade else { return (true, false, sentN) }
            sentMade = true
            return (true, true, sentN)
        }
        if send { broadcast(["t": "picture_made", "by": name]) }
        if counts, let png {
            sendPicture(png, n: n)
            recount()
        }
        return counts
    }

    /// `png` as the `picture` pieces of number `n`, in `seq` order.
    static func pieces(_ png: Data, by: String, n: Int) -> [JSON] {
        let bytes = Data(png)
        let count = max(1, (bytes.count + pieceSize - 1) / pieceSize)
        return (0 ..< count).map { i in
            let piece = bytes[i * pieceSize ..< min((i + 1) * pieceSize, bytes.count)]
            return ["t": "picture", "by": by, "n": n, "seq": i, "last": i == count - 1, "data": Wire.b64(Data(piece))]
        }
    }

    /// Sends picture `n` after the pictures before it, off the caller, so
    /// this device keeps reading meanwhile; stops if the key screens end.
    private func sendPicture(_ png: Data, n: Int) {
        let name = self.name
        lock.withLock {
            let before = sending
            sending = Task.detached(priority: .userInitiated) { [weak self] in
                await before?.value
                for piece in Self.pieces(png, by: name, n: n) {
                    guard let self, !self.lock.withLock({ self.ended }) else { return }
                    self.broadcast(piece)
                }
            }
        }
    }

    /// Harness: `m` as it is, to every open connection (a guest: the host).
    func sendRaw(_ m: JSON) { broadcast(m) }

    /// A check of the picture key passed here: `key_checked` to the others.
    func keyChecked() {
        guard lock.withLock({ !ended }) else { return }
        broadcast(["t": "key_checked", "by": name])
    }

    /// This device's key screens end (Done, the tick, Cancel, locking): `K`
    /// goes, and the host closes every connection, a guest its own.
    func end() {
        let (chs, tasks): ([SecureChannel], [Task<Void, Never>]) = lock.withLock {
            ended = true
            _key = nil
            checkKey = nil
            incoming = nil
            _received = nil
            handler = nil
            pending = []
            defer { channels = []; readers = [] }
            return (channels, readers)
        }
        tasks.forEach { $0.cancel() }
        // Queued frames (a last `key_checked`) drain first.
        chs.forEach { $0.closeSoon() }
    }

    /// Sends to every open connection (a guest: the host), ignoring failures.
    private func broadcast(_ m: JSON, except: SecureChannel? = nil) {
        let chs = lock.withLock { channels }
        for ch in chs where ch !== except { try? ch.send(m) }
    }

    private func received(_ m: JSON, from ch: SecureChannel) {
        let by = DeviceNames.clean(m["by"] as? String) ?? DeviceNames.fallback
        let event: Event?
        var clear: (@Sendable () -> Void)?
        switch m.t {
        case "picture_got":
            // For the host alone: not passed on.
            guard isHost, let n = m["n"] as? Int else { return }
            lock.withLock { gotBy[ObjectIdentifier(ch), default: 0] = max(gotBy[ObjectIdentifier(ch)] ?? 0, n) }
            recount()
            return
        case "picture_everywhere":
            guard !isHost, let n = m["n"] as? Int else { return }
            let fresh: Bool = lock.withLock {
                guard !ended, n > everywhereN else { return false }
                everywhereN = n
                return true
            }
            if fresh { report(.everywhere(n: n)) }
            return
        case "picture_made":
            event = lock.withLock {
                guard !ended else { return nil }
                if isHost { makers.insert(ObjectIdentifier(ch)) }
                let drop = !madeHere && hiding == 0 && _key != nil
                if drop {
                    // Kept only to check the picture `by` sends.
                    checkKey = _key
                    _key = nil
                    _madeOn = by
                }
                return .made(by: by, dropped: drop)
            }
        case "picture":
            // The host passes each piece on as it comes, whatever it does with it.
            guard lock.withLock({ !ended }) else { return }
            if isHost { broadcast(m, except: ch) }
            piece(m, by: by)
            return
        case "key_checked":
            event = lock.withLock {
                guard !ended else { return nil }
                _checkedOn = by
                clear = _clearFlag
                return .checked(by: by)
            }
        default:
            event = nil
        }
        guard event != nil else { return }
        // The host passes it on, unchanged, to every other guest.
        if isHost { broadcast(m, except: ch) }
        clear?()
        if let event { report(event) }
        if m.t == "picture_made" { recount() }
    }

    /// The host: once every device has the picture shown here (made here,
    /// or the one it follows with no later one coming): this device and
    /// each guest still connected that made none of its own
    /// (`picture_got` with that `n` or later), `picture_everywhere` to the
    /// guests and `.everywhere` here. Called whenever any of that changes.
    private func recount() {
        guard isHost else { return }
        let n: Int? = lock.withLock {
            guard !ended else { return nil }
            let mine = madeHere ? sentN : (_received?.n ?? 0)
            guard mine > 0, mine > everywhereN, madeHere || pendingN <= mine else { return nil }
            for ch in channels where !makers.contains(ObjectIdentifier(ch)) {
                if (gotBy[ObjectIdentifier(ch)] ?? 0) < mine { return nil }
            }
            everywhereN = mine
            return mine
        }
        guard let n else { return }
        broadcast(["t": "picture_everywhere", "by": name, "n": n])
        report(.everywhere(n: n))
    }

    /// One piece of a picture another device made. Taken only by a device
    /// that dropped `K` for `by`'s `picture_made` (it made none and is
    /// hiding none). A picture's pieces come in `seq` order from 0; one
    /// that skips or repeats a `seq`, or grows too large, is dropped. Only
    /// a picture later than the last whole one is taken.
    private func piece(_ m: JSON, by: String) {
        enum Outcome { case none, dropped(Int), whole(Int, Data, HiddenPicture) }
        let outcome: Outcome = lock.withLock {
            if isHost, by == _madeOn, let n = m["n"] as? Int, n > pendingN { pendingN = n }
            guard !ended, !madeHere, hiding == 0, let k = checkKey, by == _madeOn,
                  let n = m["n"] as? Int, n > wholeN, n > droppedN else { return .none }
            if let cur = incoming, n < cur.n { return .none }
            func drop() -> Outcome {
                incoming = nil
                droppedN = n
                return .dropped(n)
            }
            guard let seq = m["seq"] as? Int, let last = m["last"] as? Bool, let b64 = m["data"] as? String,
                  let data = Data(base64Encoded: b64) else { return drop() }
            var cur = incoming.flatMap { $0.n == n ? $0 : nil } ?? (n: n, next: 0, data: Data())
            guard seq == cur.next else { return drop() }
            cur.data.append(data)
            cur.next += 1
            guard cur.data.count <= Self.maxPicture else { return drop() }
            guard last else {
                incoming = cur
                return .none
            }
            incoming = nil
            wholeN = n
            return .whole(n, cur.data, k)
        }
        switch outcome {
        case .none: return
        case .dropped(let n): report(.pictureDropped(by: by, n: n))
        case .whole(let n, let png, let k):
            // Read as any chosen picture is, off the reader: kept only if it is K's.
            Task.detached(priority: .userInitiated) { [weak self] in
                var pic: ReceivedPicture?
                if let px = PictureCodec.rgba(from: png),
                   let key = try? EmergencyKey.fromPicture(rgba: px.rgba, width: UInt32(px.width), height: UInt32(px.height)),
                   key.isKeyOf(picture: k),
                   let image = PictureCodec.image(rgba: px.rgba, width: px.width, height: px.height) {
                    pic = ReceivedPicture(by: by, n: n, png: png, image: image)
                }
                guard let self else { return }
                let event: Event? = self.lock.withLock {
                    guard !self.ended else { return nil }
                    guard let pic else { return .pictureDropped(by: by, n: n) }
                    // A later picture, checked first, stays.
                    guard n > (self._received?.n ?? 0) else { return nil }
                    self._received = pic
                    return .picture(by: by, n: n)
                }
                if let event { self.report(event) }
                // It is here: the host counts it; a guest tells the host.
                if case .picture = event {
                    if self.isHost { self.recount() } else { self.broadcast(["t": "picture_got", "by": self.name, "n": n]) }
                }
            }
        }
    }

    /// A connection closed. A guest drops `K`; the host carries on with the
    /// guests it still has, and its own `K`.
    private func lost(_ ch: SecureChannel) {
        let event: Event? = lock.withLock {
            guard !ended else { return nil }
            channels.removeAll { $0 === ch }
            gotBy[ObjectIdentifier(ch)] = nil
            guard !isHost, !_closed else { return nil }
            _closed = true
            _key = nil
            checkKey = nil
            incoming = nil
            return .closed(made: madeHere)
        }
        if let event { report(event) }
        // A host counts without the guest gone.
        recount()
    }

    private func report(_ e: Event) {
        let h: (@Sendable (Event) -> Void)? = lock.withLock {
            if handler == nil { pending.append(e) }
            return handler
        }
        h?(e)
    }

    /// The usual `clearFlag`: the saved vault's "key not checked" flag goes,
    /// if it keeps one (the decoy vault keeps none).
    static func flagClearer(store: VaultStore, vault: StoredVault) -> @Sendable () -> Void {
        {
            guard !vault.isDecoy, let fresh = try? store.load(vault.slot, name: vault.name), fresh.keyNotChecked else { return }
            do { try store.setKeyUnchecked(vault, false, reload: true) } catch { Log.net("emergency: flag: \(error)") }
        }
    }
}

enum EmergencyHost {
    /// Export, on the unlocked device `stored` (any device): the vault's other
    /// devices scan in turn (`showQR` step 1, and 2 with three devices),
    /// then they all reshare. Saves this device's new share (and, with two
    /// devices, the "key not checked" flag) and returns the key: its QR text,
    /// or its picture. In the decoy vault the same messages run, nothing is
    /// saved anywhere, and the key holds a share of nothing.
    static func export(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault, store: VaultStore,
                       form: EmergencyForm, name: String,
                       showQR: (_ step: UInt8, _ qr: String) -> Void,
                       working: @escaping @Sendable () -> Void = {},
                       joined: (JoinProgress) -> Void = { _ in },
                       rootLoss: @escaping SigningRoot.Ask = { false }) async throws -> EmergencyMade {
        if case .qr(let passphrase) = form, let why = EmergencyKeys.problem(passphrase, name: stored.name) {
            throw EmergencyError.passphrase(why)
        }
        var guests: [(id: UInt8, ch: SecureChannel)] = []
        var offer: HostServer.Offer?
        let abort = Abort(server: server)
        do {
            let h = stored.deviceId
            // Every device of the vault deals, to those devices and the key.
            let ids = stored.deviceIds
            guard ids.contains(h), ids.count >= 2 else { throw VultiError.UnknownDevice }
            let participants = Data(ids)
            let members = [UInt8](emergencyMembers(participants: participants))
            let challenge = try stored.vault.unlockChallenge()
            var join = JoinProgress.pairing(stored).with(h, name)
            joined(join)
            for step in 1 ... UInt8(ids.count - 1) {
                let o = try server.offer(.unlock, identity: identity, allowedPeers: stored.peers(except: h))
                offer = o
                abort.offer = o
                showQR(step, try server.qrText(o, vaultName: stored.name))
                let ch = try await o.accept()
                offer = nil
                abort.offer = nil
                abort.add(ch)
                guard let id = stored.roster.id(of: ch.session.peerIdentity()), id != h,
                      ids.contains(id) else {
                    ch.fail("unknown device")
                    throw VultiError.UnknownDevice
                }
                guard !guests.contains(where: { $0.id == id }) else {
                    ch.fail("scan with the third device")
                    throw EmergencyError.sameDevice
                }
                guests.append((id, ch))
                try ch.send(["t": "emergency_request", "challenge": Wire.b64(challenge), "host": name])
                _ = try await ch.next("emergency_ready")
                join = join.with(id, stored.names[id])
                joined(join)
            }
            working()

            // 2. Every device deals, to the devices and 4.
            let oldPublic = try stored.share.publicShares()
            for g in guests {
                try g.ch.send(["t": "emergency_deal", "public_shares": Wire.b64(oldPublic),
                               "participants": ids.map { Int($0) }])
            }
            let me = try ReshareSession(current: stored.share, participants: participants)
            var dealings: [UInt8: Data] = [h: try me.dealing()]
            // Shares by recipient, then by dealer.
            var shares: [UInt8: [UInt8: Data]] = [:]
            for r in members { shares[r] = [h: try me.shareFor(recipient: r)] }
            for g in guests {
                let m = try await g.ch.next("dealing")
                dealings[g.id] = try m.bytes("dealing")
                let theirs = try Wire.parseIdMap(m["shares"], field: "shares")
                let wanted = Set(members).subtracting([g.id])
                guard Set(theirs.keys) == wanted else { throw ProtocolError.mismatch("shares") }
                for (r, s) in theirs { shares[r]?[g.id] = s }
            }

            // 3. Each guest gets the dealings and its shares from the others.
            for g in guests {
                let forIt = (shares[g.id] ?? [:]).filter { $0.key != g.id }
                try g.ch.send(["t": "dealings", "dealings": Wire.idMap(dealings), "shares": Wire.idMap(forIt)])
            }
            for g in guests {
                guard try await g.ch.next("ready").bytes("vault_key") == stored.vaultPublicKey else {
                    throw ProtocolError.mismatch("vault key")
                }
            }
            let finalize = { (id: UInt8) in
                try emergencyFinalize(deviceId: id, oldPublicShares: oldPublic, participants: participants,
                                      dealings: ordered(dealings), sharesForMe: shares[id] ?? [:])
            }
            // The decoy vault asks the same, and keeps no share; its key opens nothing.
            let new = try finalize(h)
            try await SigningRoot.check(stored.share, new, guests.map(\.ch), ask: rootLoss)
            var mine: KeyShare?
            var key: KeyShare?
            if !stored.isDecoy {
                mine = new
                key = try finalize(emergencyDeviceId())
                guard mine?.vaultPublicKey() == stored.vaultPublicKey else { throw ProtocolError.mismatch("vault key") }
            }
            // Sealed before anything is saved, so nothing can fail after. A
            // picture key: the key's share sealed under it, which every
            // device keeps with its own (docs/SPEC.md 6.18).
            let made: EmergencyExport
            var commit: JSON = ["t": "emergency_commit"]
            var decoyPicture: HiddenPicture?
            var picture: HiddenPicture?
            switch form {
            case .qr(let passphrase):
                made = .qr(try EmergencyKeys.seal(key, decoyEpoch: stored.share.epoch() + 1,
                                                  passphrase: passphrase, name: stored.name))
            case .picture:
                // The decoy vault: a picture key that seals nothing.
                let p = key == nil ? HiddenPicture.decoy() : HiddenPicture()
                let sealed = try key.map { try p.seal(share: $0) } ?? EmergencyKeys.decoySealed()
                commit["sealed_key"] = Wire.b64(sealed)
                mine = mine?.withSealedKey(sealed: sealed)
                if key == nil { decoyPicture = p }
                picture = p
                made = .picture(p)
            }

            // 4-5. The guests save on the commit, and this device saves at
            // once, with nothing awaited in between: a cancel (Lock, the
            // screen closed) can no longer leave the guests on the new key
            // and this device on the old one. Two devices: the key is not
            // checked yet. The share from before stays beside the new one
            // until each guest says it saved: with one that did not, this
            // device still unlocks from it.
            let two = ids.count == 2
            // From the commit on each guest answers for itself: one that
            // drops no longer fails the wait for another's "saved".
            guests.forEach { $0.ch.mailbox.onFail = nil }
            // A guest the commit reached may save: this device too, if any.
            let sent = guests.filter { (try? $0.ch.send(commit)) != nil }
            if sent.isEmpty { throw ProtocolError.cancelled }
            if let mine {
                try store.reshared(stored, share: mine, roster: stored.roster, keyUnchecked: two,
                                   pending: Set(guests.map(\.id)))
            }
            // Every guest is heard out, so each that saved is known to hold
            // the new key; those that did not are named. Each `saved`
            // carries that guest's partial: this device opens the vault
            // with one at the end. Not without end, and not ended by Cancel
            // (this device has saved): `KeyChangeWait.saved` for all the
            // guests together, after which a guest whose connection is open
            // but silent has not confirmed, like one whose connection closed.
            var saved: [(id: UInt8, ch: SecureChannel)] = []
            var partials: [Data?] = []
            var silent: [UInt8] = []
            let end = Date().addingTimeInterval(KeyChangeWait.saved)
            for g in guests {
                do {
                    guard sent.contains(where: { $0.id == g.id }) else { throw ProtocolError.cancelled }
                    partials.append(EndUnlocked.partial(of: try await g.ch.next("saved", within: end.timeIntervalSinceNow)))
                    if let mine { store.confirmed([g.id], epoch: mine.epoch(), in: stored) }
                    saved.append(g)
                } catch {
                    silent.append(g.id)
                    g.ch.fail("not confirmed")
                }
            }
            silent.sort()
            // The key was made and this device is on it, whoever confirmed:
            // from here nothing throws, and the run returns the key.
            // The vault as the slot holds it now, after this device's save
            // and every confirmation: its share is the new one (the one from
            // before, if kept, is beside it and is not used here).
            let here = EndUnlocked.reloaded(stored, store: store)
            // Every device that saved shows the key too: the QR code, or the
            // picture choice with the same picture key (the decoy vault's in
            // the decoy vault), over connections that stay open. `all:
            // false`: not every device saved, so each keeps its previous
            // share (absent: all saved, and it goes). With this device's
            // partial, so each that saved opens the vault at the end; one
            // that did not gets no partial and stays locked.
            var done: JSON = ["t": "done"].merging(EndUnlocked.field(here)) { $1 }
            if let wire = made.wire { done["key"] = wire }
            if let picture { done["picture_key"] = Wire.b64(picture.bytes()) }
            if !silent.isEmpty { done["all"] = false }
            for g in saved { try? g.ch.send(done) }
            var link: PictureKeyLink?
            if let picture {
                let l = PictureKeyLink(host: saved.map(\.ch), key: picture, name: name)
                if two, mine != nil { l.clearFlag = PictureKeyLink.flagClearer(store: store, vault: stored) }
                link = l
            } else {
                saved.forEach { $0.ch.closeSoon() }
            }
            return EmergencyMade(key: made, check: two ? EmergencyCheck(share: mine, decoyEpoch: stored.share.epoch() + 1,
                                                                       decoyPicture: decoyPicture) : nil,
                                 link: link, opened: EndUnlocked.open(here, withAny: partials),
                                 notConfirmed: silent.isEmpty ? nil : EmergencyMade.namedTogether(
                                     silent.map { stored.names[$0] ?? DeviceNames.fallback }),
                                 notConfirmedSeveral: silent.count > 1)
        } catch {
            if let offer { server.withdraw(offer) }
            let reason = error.reason
            guests.forEach { $0.ch.fail(reason) }
            throw error
        }
    }
}

enum EmergencyGuest {
    /// "Making an emergency key", while the host waits for the third device.
    struct Hooks: Sendable {
        let store: VaultStore
        let making: @Sendable (_ hostName: String) -> Void
        /// Who has joined so far, for the joining steps.
        var joined: @Sendable (JoinProgress) -> Void = { _ in }
        var rootLoss: SigningRoot.Ask = { false }
    }

    /// One of the vault's other devices, after `emergency_request` from `h`
    /// (its challenge already checked against `stored`). Returns the key the
    /// host made, to show here too; nil from a host that does not send it.
    /// A picture key comes with its live link to the host (`name` is this
    /// device's, for `picture_made` and `key_checked`), and in a two-device
    /// vault the check its run ends with if the picture is made here.
    static func take(_ ch: SecureChannel, stored: StoredVault, host h: UInt8, request: JSON, name: String,
                     _ hooks: Hooks) async throws -> EmergencyMade? {
        let me = stored.deviceId
        guard h != me else { throw ProtocolError.unexpected("emergency_request from this device") }
        let hostName = DeviceNames.clean(request["host"] as? String) ?? stored.names[h] ?? DeviceNames.fallback
        hooks.making(hostName)
        // The steps: the host and this device have joined; the others while the host waits.
        let join = JoinProgress.pairing(stored).with(h, hostName).with(me, name)
        hooks.joined(join)
        try ch.send(["t": "emergency_ready"])

        // 2. The same sharing as the host's; deal to the others and the key.
        let oldPublic = try stored.share.publicShares()
        let deal = try await ch.next("emergency_deal")
        // The deal comes once every device has scanned.
        hooks.joined(join.allJoined())
        guard try deal.bytes("public_shares") == oldPublic else {
            throw ProtocolError.mismatch("public shares")
        }
        // The devices taking part (absent: the three).
        var ids: [UInt8] = [1, 2, 3]
        if let list = deal["participants"] {
            guard let nums = list as? [NSNumber] else { throw ProtocolError.malformed("participants") }
            ids = nums.compactMap { (1...3).contains($0.intValue) ? UInt8($0.intValue) : nil }
            guard ids.count == nums.count, ids == Set(ids).sorted() else { throw ProtocolError.malformed("participants") }
        }
        guard ids.count >= 2, ids.contains(me), ids.contains(h) else { throw ProtocolError.mismatch("participants") }
        let participants = Data(ids)
        let members = [UInt8](emergencyMembers(participants: participants))
        let session = try ReshareSession(current: stored.share, participants: participants)
        let myDealing = try session.dealing()
        var out: [UInt8: Data] = [:]
        for r in members where r != me { out[r] = try session.shareFor(recipient: r) }
        try ch.send(["t": "dealing", "dealing": Wire.b64(myDealing), "shares": Wire.idMap(out)])

        // 3. The dealings and this device's new share.
        let m = try await ch.next("dealings")
        let dealings = try Wire.parseIdMap(m["dealings"], field: "dealings")
        var mine = try Wire.parseIdMap(m["shares"], field: "shares")
        guard Set(dealings.keys) == Set(ids), dealings[me] == myDealing,
              Set(mine.keys) == Set(ids).subtracting([me]) else { throw ProtocolError.mismatch("dealings") }
        mine[me] = try session.shareFor(recipient: me)
        var share = try emergencyFinalize(deviceId: me, oldPublicShares: oldPublic, participants: participants,
                                          dealings: ordered(dealings), sharesForMe: mine)
        // Before `ready`: without it the host sends no commit, and nobody saves.
        try await SigningRoot.check(stored.share, share, [ch], ask: hooks.rootLoss)
        try ch.send(["t": "ready", "vault_key": Wire.b64(share.vaultPublicKey())])

        // 4. Save on the host's word; the decoy vault saves nothing. A
        // picture key: the key's share sealed under it, kept with this one.
        let commit = try await ch.next("emergency_commit")
        if commit["sealed_key"] != nil { share = share.withSealedKey(sealed: try commit.bytes("sealed_key")) }
        // The share from before stays until the host's `done`: that comes
        // once every device has saved. Without it, some may be on the old one.
        if !stored.isDecoy {
            try hooks.store.reshared(stored, share: share, roster: stored.roster, pending: Set(ids).subtracting([me]))
        }
        // With its partial, from the share just saved: the host opens the vault with it at the end.
        try ch.send(["t": "saved"].merging(EndUnlocked.savedField(stored, store: hooks.store)) { $1 })
        // This device has saved: Cancel no longer ends its run, and it waits
        // `KeyChangeWait.done` for the host, then "No answer". Without
        // `done` the share from before stays, and the vault stays locked.
        let done = try await ch.next("done", within: KeyChangeWait.done)
        // `all: false`: a device did not say it saved. The key is shown here
        // as ever, and the share from before stays.
        if !stored.isDecoy, done["all"] as? Bool != false { hooks.store.confirmed(nil, epoch: share.epoch(), in: stored) }
        // The host's partial: the vault opens here too (none from an older host: left locked),
        // as the slot holds it after that.
        let opened = EndUnlocked.open(EndUnlocked.reloaded(stored, store: hooks.store), with: EndUnlocked.partial(of: done))
        // A picture key: the same picture choice as the host's, while the
        // connection stays open ("The picture on every device").
        if done["picture_key"] != nil, let picture = try? HiddenPicture.fromBytes(bytes: try done.bytes("picture_key")) {
            let link = PictureKeyLink(guest: ch, key: picture, name: name, hostName: hostName)
            link.clearFlag = PictureKeyLink.flagClearer(store: hooks.store, vault: stored)
            // A two-device vault: made here, the run ends with the check.
            let check = ids.count == 2
                ? EmergencyCheck(share: stored.isDecoy ? nil : share, decoyEpoch: stored.share.epoch() + 1,
                                 decoyPicture: stored.isDecoy ? picture : nil)
                : nil
            return EmergencyMade(key: .picture(picture), check: nil, link: link, checkIfMade: check, opened: opened)
        }
        ch.close()
        // Saved already: a key that does not read is not shown, but the
        // export stands.
        guard let key = (try? EmergencyExport(wire: done["key"])) ?? nil else { return nil }
        return EmergencyMade(key: key, check: nil, opened: opened)
    }
}

extension AddDeviceHost {
    /// Add device on a device opened with the emergency key
    /// (docs/APP-PROTOCOL.md "Add device with the emergency key"): the key
    /// is the second participant, so only the new device scans. It takes
    /// the lower of the two ids that are not this device's.
    ///
    /// A one-device vault (docs/SPEC.md 6.27 "Add device") becomes a
    /// two-device vault in this one step: the new set is 1, 2 and a new
    /// emergency key (4), whose share is returned (and sent to the new
    /// device) for the key screens, as a two-device setup ends. Both old
    /// keys stop working.
    struct Added: @unchecked Sendable {
        /// The new device's id.
        let id: UInt8
        /// A one-device vault's new emergency key (id 4); never saved.
        let key: KeyShare?
        /// The vault, opened here with the new device's partial
        /// (docs/APP-PROTOCOL.md "Ending unlocked"); nil: left locked.
        var opened: Reopened? = nil
    }

    static func runWithEmergencyKey(server: HostServer, identity: IdentityKeyProvider, stored: StoredVault,
                                    emergency: KeyShare, store: VaultStore, decoyVault: Data?,
                                    showQR: (_ qr: String) -> Void,
                                    working: @escaping @Sendable () -> Void = {},
                                    name: String = "",
                                    joined: (JoinProgress) -> Void = { _ in }) async throws -> Added {
        var channel: SecureChannel?
        var offer: HostServer.Offer?
        do {
            let h = stored.deviceId
            let k = emergency.deviceId()
            let one = stored.isOneDevice
            let lost = [UInt8(1), 2, 3].filter { $0 != h }.min()!
            // The steps: this device and the new one; the key stands in for the other device.
            var join = JoinProgress(newcomer: lost, devices: 2, members: [h, lost].sorted()).with(h, name)
            joined(join)
            let o = try server.offer(.reshare, identity: identity, allowedPeers: nil)
            offer = o
            showQR(try server.qrText(o, vaultName: stored.name))
            let chN = try await o.accept()
            offer = nil
            channel = chN
            let confirmed = try await chN.next("confirmed")
            let newKey = chN.session.peerIdentity()
            let myIdentity = try ownIdentity(identity: identity)
            guard !Pin.same(newKey, myIdentity), !stored.roster.holds(newKey) else {
                throw AddDeviceError.notNew
            }
            try chN.send(["t": "assigned", "device_id": Int(lost)])
            join = join.with(lost, confirmed["name"] as? String)
            joined(join)
            working()

            var roster = stored.roster
            roster[lost] = newKey
            let oldPublic = try stored.share.publicShares()
            var rosterMsg: JSON = ["t": "roster", "devices": Wire.idMap(roster), "public_shares": Wire.b64(oldPublic),
                                   "emergency": true]
            // A one-device vault's picture key is id 5 (docs/SPEC.md 6.27).
            if k != emergencyDeviceId() { rosterMsg["key_id"] = Int(k) }
            // The new set is a two-device vault's: 1, 2 and a new key.
            if one { rosterMsg["one_device"] = true }
            try chN.send(rosterMsg)

            // 5-6. Both dealings and both shares come from here.
            let participants = Data([h, k].sorted())
            let mine = try ReshareSession(current: stored.share, participants: participants)
            let key = try ReshareSession(current: emergency, participants: participants)
            let dealings: [UInt8: Data] = [h: try mine.dealing(), k: try key.dealing()]
            try chN.send(["t": "dealings", "dealings": Wire.idMap(dealings)])
            try chN.send(["t": "share", "from": Int(h), "share": Wire.b64(try mine.shareFor(recipient: lost))])
            try chN.send(["t": "share", "from": Int(k), "share": Wire.b64(try key.shareFor(recipient: lost))])

            // 7.
            func finalize(_ id: UInt8) throws -> KeyShare {
                let shares = [h: try mine.shareFor(recipient: id), k: try key.shareFor(recipient: id)]
                return one
                    ? try addDeviceFinalize(deviceId: id, oldPublicShares: oldPublic, participants: participants,
                                            dealings: ordered(dealings), sharesForMe: shares)
                    : try reshareFinalize(deviceId: id, oldPublicShares: oldPublic, participants: participants,
                                          dealings: ordered(dealings), sharesForMe: shares)
            }
            let share = try finalize(h)
            let made = one ? try finalize(emergencyDeviceId()) : nil
            guard share.vaultPublicKey() == stored.vaultPublicKey,
                  made.map({ $0.vaultPublicKey() == stored.vaultPublicKey }) ?? true,
                  try await chN.next("ready").bytes("vault_key") == stored.vaultPublicKey else {
                throw ProtocolError.mismatch("vault key")
            }
            if stored.isDecoy { throw AddDeviceError.failed }

            // 8-10. The vault's records first, as `log` parts, so it opens there with its passwords.
            EndUnlocked.sendLog(chN, log: EndUnlocked.reloaded(stored, store: store)?.log ?? stored.log)
            var vaultMsg: JSON = ["t": "vault", "vault": Wire.b64(try stored.vault.toBytes())]
            if let decoyVault, !decoyVault.isEmpty { vaultMsg["decoy"] = Wire.b64(decoyVault) }
            try chN.send(vaultMsg)
            let newSaved = try await chN.next("saved")
            // A one-device vault: the new key goes to the new device too,
            // which shows it as well; neither has checked it yet.
            try store.reshared(stored, share: share, roster: roster, keyUnchecked: one, pending: [])
            let saved = EndUnlocked.reloaded(stored, store: store)
            var doneMsg: JSON = ["t": "done"].merging(EndUnlocked.field(saved)) { $1 }
            if let made { doneMsg["key"] = Wire.b64(try made.toBytes()) }
            try chN.send(doneMsg)
            joined(join.completed())
            chN.closeSoon()
            return Added(id: lost, key: made, opened: EndUnlocked.open(saved, with: EndUnlocked.partial(of: newSaved)))
        } catch {
            if let offer { server.withdraw(offer) }
            channel?.fail(error.reason)
            throw error
        }
    }
}

/// Make a new code and key, in a one-device vault (docs/APP-PROTOCOL.md "A one-device
/// vault"): the device and the key it was opened with deal to 1, 4 and 5,
/// all here. Nothing is saved until `commit`, after the new code and key are
/// checked: the old share and keys keep working until then.
enum OneDeviceKeys {
    struct Made: @unchecked Sendable {
        /// This device's new share, keeping share 5 sealed under `picture`.
        let share: KeyShare
        /// The new QR code's share (4) and the picture key's (5). Never saved.
        let key: KeyShare
        let spare: KeyShare
        /// The new picture key, and share 5 sealed under it (also in the code).
        let picture: HiddenPicture
        let sealedSpare: Data
    }

    static func reshare(_ stored: StoredVault, key: KeyShare) throws -> Made {
        try reshare(stored.share, key)
    }

    /// Two shares of a one-device vault, both held here, deal to 1, 4 and
    /// 5: this device's new share and a new code and key, all at a new epoch.
    static func reshare(_ a: KeyShare, _ b: KeyShare) throws -> Made {
        let (x, y) = (a.deviceId(), b.deviceId())
        let participants = Data([x, y].sorted())
        let sa = try ReshareSession(current: a, participants: participants)
        let sb = try ReshareSession(current: b, participants: participants)
        let dealings: [UInt8: Data] = [x: try sa.dealing(), y: try sb.dealing()]
        let old = try a.publicShares()
        func finalize(_ id: UInt8) throws -> KeyShare {
            try newKeysFinalize(deviceId: id, oldPublicShares: old, participants: participants, dealings: ordered(dealings),
                                sharesForMe: [x: try sa.shareFor(recipient: id), y: try sb.shareFor(recipient: id)])
        }
        let share = try finalize(1), key = try finalize(emergencyDeviceId()), spare = try finalize(spareKeyId())
        guard [share, key, spare].allSatisfy({ $0.vaultPublicKey() == a.vaultPublicKey() }) else {
            throw ProtocolError.mismatch("vault key")
        }
        let picture = HiddenPicture()
        let sealed = try picture.seal(share: spare)
        return Made(share: share.withSealedKey(sealed: sealed), key: key, spare: spare, picture: picture, sealedSpare: sealed)
    }

    /// Both new keys are checked: this device's new share replaces the old
    /// one (in the vault's slot and its decoy's), and the old code and key stop working.
    static func commit(_ stored: StoredVault, share: KeyShare, store: VaultStore) throws {
        try store.reshared(stored, share: share, roster: stored.roster, pending: [])
    }
}

/// Restore on a new device (docs/SPEC.md 6.27, docs/APP-PROTOCOL.md "A
/// one-device vault"): a one-device vault from a backup and its code and key,
/// on a device with no vault of that name. Nothing is saved until the new
/// keys are checked (`commit`); until then the old code and key and the backup can
/// do it again anywhere.
enum RestoreOnNewDevice {
    struct Prepared: @unchecked Sendable {
        /// The vault as it will be saved: id 1, this device's roster, the
        /// backup's log, the new share.
        let stored: StoredVault
        let unlocked: UnlockedVault
        let decoy: Vault
        /// The new keys' shares (4 and 5). Never saved.
        let made: OneDeviceKeys.Made
        /// The backup's files follow its head; restored after the save.
        let files: Int
    }

    /// `head` is the backup's preamble and head (`VaultBackup.head`); `a`
    /// and `b` the code and the key, in either order.
    static func prepare(head: Data, _ a: EmergencyKey, _ b: EmergencyKey, identity: IdentityKeyProvider,
                        name: String, slot: VaultSlot, decoySlot: VaultSlot?) throws -> Prepared {
        let r = try restoreUnlock(head: head, a: a, b: b)
        let opened = try r.unlocked.openBackup(vault: r.vault, head: head)
        let log = VaultLog()
        _ = try log.apply(vault: r.vault, delta: try opened.log.deltaFor(theirSummary: try log.summary()))
        let made = try OneDeviceKeys.reshare(r.key, r.spare)
        // The decoy vault: the one the backup names, which starts empty here
        // (its log was the lost device's); a new one if it names none.
        let now = VaultOps.now()
        let contents = try r.unlocked.reconcile(vault: r.vault, log: log, now: now)
        let decoy: Vault
        if let d = contents.decoy, let v = try? Vault.fromBytes(bytes: d.vault) {
            decoy = v
        } else {
            decoy = try r.unlocked.createDecoy(share: made.share)
            let record = try decoyEntry(state: DecoyState(vault: try decoy.toBytes(), ids: [], createdAt: now, updatedAt: now))
            log.add(sealed: try r.unlocked.sealEntry(vault: r.vault, entry: record))
        }
        let stored = StoredVault(name: try normalizeVaultName(name: name), slot: slot, deviceId: 1,
                                 roster: [1: try ownIdentity(identity: identity)], vault: r.vault, share: made.share, log: log,
                                 decoySlot: decoySlot)
        return Prepared(stored: stored, unlocked: r.unlocked, decoy: decoy, made: made, files: opened.blobs.count)
    }

    /// Both new keys are checked: the vault is saved here.
    static func commit(_ p: Prepared, store: VaultStore) throws {
        try store.saveSetup(p.stored, decoy: p.decoy)
    }
}

extension RestoreOnNewDevice {
    /// One line for a refused restore (docs/APP-UI.md "Restore on a new device").
    static func describe(_ error: Error) -> String {
        if case VultiError.Other(let reason) = error {
            if reason.hasPrefix("this backup is from another vault") { return tr("This backup isn't from this vault") }
            if !reason.isEmpty { return Words.capital(say(reason)) }
        }
        if case VultiError.Malformed = error { return tr("This file is not a Vulti backup") }
        if case BackupError.notBackup = error { return tr("This file is not a Vulti backup") }
        return FailureText.describe(error)
    }
}
