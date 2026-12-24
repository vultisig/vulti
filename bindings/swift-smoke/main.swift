// End-to-end check of the Swift bindings: three devices set up a vault,
// unlock, lose a device, reshare, and use the quick tier.
//
// SoftwareKey has the same shape as the production key, which swaps
// P256.KeyAgreement.PrivateKey for SecureEnclave.P256.KeyAgreement.PrivateKey
// created with a per-use biometric access control.
import CryptoKit
import Foundation

final class SoftwareKey: DeviceKeyProvider, @unchecked Sendable {
    let key = P256.KeyAgreement.PrivateKey()
    private(set) var uses = 0
    func ecdh(peerPublicKey: Data) throws -> Data {
        uses += 1
        let peer = try P256.KeyAgreement.PublicKey(x963Representation: peerPublicKey)
        return try key.sharedSecretFromKeyAgreement(with: peer).withUnsafeBytes { Data($0) }
    }
}

final class CancelledKey: DeviceKeyProvider, @unchecked Sendable {
    func ecdh(peerPublicKey: Data) throws -> Data {
        throw VultiError.DeviceKey(reason: "user cancelled")
    }
}

func check(_ ok: Bool, _ what: String) {
    print(ok ? "ok   " : "FAIL ", what)
    if !ok { exit(1) }
}

let ids: [UInt8] = [1, 2, 3]

// --- setup ---
let context = Data("pairing-session-42".utf8)
let sessions = try ids.map { try SetupSession(deviceId: $0, context: context) }
let dealings = try sessions.map { try $0.dealing() }
var shares: [KeyShare] = []
for me in ids {
    var mine: [UInt8: Data] = [:]
    for (dealer, s) in zip(ids, sessions) { mine[dealer] = try s.shareFor(recipient: me) }
    shares.append(try sessions[Int(me) - 1].finalize(dealings: dealings, sharesForMe: mine))
}
check(shares[0].vaultPublicKey() == shares[2].vaultPublicKey(), "three devices agree on the vault key")
check(shares[0].vaultPublicKey().count == 97, "the vault key is P-384, X9.63")

// --- add while locked, then full unlock with devices 1 + 2 ---
let vault = try Vault.fromBytes(bytes: try Vault.create(share: shares[0]).toBytes())
let entry = Entry(id: "e1", host: "bank.com", username: "alice", password: "hunter2",
                  notes: "pin 1234", quick: true, createdAt: 1_800_000_000, updatedAt: 1_800_000_000, deleted: false)
let sealed = try vault.sealEntry(entry: entry)
let challenge = try vault.unlockChallenge()

func unlock(_ a: KeyShare, _ b: KeyShare) throws -> UnlockedVault {
    try vault.unlock(publicShares: try a.publicShares(),
                     partials: [try a.partialUnlock(challenge: challenge), try b.partialUnlock(challenge: challenge)])
}
check(try unlock(shares[0], shares[1]).openEntry(sealed: sealed) == entry, "two devices unlock and read the entry")

do {
    _ = try vault.unlock(publicShares: try shares[0].publicShares(),
                         partials: [try shares[0].partialUnlock(challenge: challenge)])
    check(false, "one device must not unlock")
} catch VultiError.NotEnoughDevices {
    check(true, "one device alone is refused")
}

// --- key share survives keychain storage ---
let restored = try KeyShare.fromBytes(bytes: try shares[1].toBytes())
check(try unlock(shares[0], restored).openEntry(sealed: sealed) == entry, "stored key share still works")

// --- device 3 lost: 1 and 2 reshare, a new device takes id 3 ---
let participants = Data([1, 2])
let oldPublic = try shares[0].publicShares()
let re = try [shares[0], shares[1]].map { try ReshareSession(current: $0, participants: participants) }
let reDealings = try re.map { try $0.dealing() }
var fresh: [KeyShare] = []
for me in ids {
    let mine: [UInt8: Data] = [1: try re[0].shareFor(recipient: me), 2: try re[1].shareFor(recipient: me)]
    fresh.append(try reshareFinalize(deviceId: me, oldPublicShares: oldPublic, participants: participants,
                                     dealings: reDealings, sharesForMe: mine))
}
check(fresh[2].vaultPublicKey() == shares[0].vaultPublicKey(), "reshare keeps the vault key")
check(fresh[2].epoch() == 1, "epoch advanced")
check(try unlock(fresh[0], fresh[2]).openEntry(sealed: sealed) == entry, "new device unlocks the old entry")
do {
    _ = try unlock(fresh[0], shares[2])
    check(false, "lost share must not work")
} catch VultiError.StaleShare {
    check(true, "lost device's share is rejected as stale")
}

// --- emergency key: all three deal to 1, 2, 3 and 4; the QR plus any one device opens ---
let all = Data([1, 2, 3])
let emPublic = try fresh[0].publicShares()
let em = try fresh.map { try ReshareSession(current: $0, participants: all) }
let emDealings = try em.map { try $0.dealing() }
let emShares = try ([1, 2, 3, emergencyDeviceId()] as [UInt8]).map { me in
    try emergencyFinalize(deviceId: me, oldPublicShares: emPublic, participants: all, dealings: emDealings,
                          sharesForMe: Dictionary(uniqueKeysWithValues: try zip(ids, em).map { ($0, try $1.shareFor(recipient: me)) }))
}
let emQR = try sealEmergencyKey(share: emShares[3], passphrase: "lantern 42 river", vaultName: "main")
check(isEmergencyKey(text: emQR) && emQR.count == 332, "the emergency key is a \(emQR.count)-character QR")
let opened4 = try EmergencyKey.open(text: emQR, passphrase: "lantern 42 river")
check(try unlock(emShares[1], try opened4.shareFor(own: emShares[1])).openEntry(sealed: sealed) == entry,
      "the emergency key and one device unlock")
do { _ = try EmergencyKey.open(text: emQR, passphrase: "lantern 42 rivers"); check(false, "wrong passphrase") } catch {
    check(true, "a wrong passphrase is refused")
}
do { _ = try opened4.shareFor(own: fresh[0]); check(false, "old epoch") } catch VultiError.StaleShare {
    check(true, "the key does not belong to the shares from before the export")
}
do { _ = try sealEmergencyKey(share: emShares[3], passphrase: " Main  Vault one", vaultName: "main vault one"); check(false, "name") } catch {
    check(true, "the vault's name is refused as the passphrase")
}
// The picture key seals the key's share for the devices to keep.
check(try HiddenPicture().seal(share: emShares[3]).count == emergencyDecoySealed().count,
      "the picture key seals the share; the decoy's is as long")
do { _ = try EmergencyKey.fromPicture(rgba: Data(repeating: 128, count: 300 * 300 * 4), width: 300, height: 300); check(false, "empty") } catch VultiError.Other {
    check(true, "an image with no key in it is refused")
}

// --- quick tier through a platform key ---
let key = SoftwareKey()
let store = QuickStore()
try store.upsert(key: key, host: "login.bank.com", credential: Credential(username: "alice", password: "hunter2"))
store.addDecoys(count: 4)
let reloaded = try QuickStore.fromBytes(bytes: try store.toBytes())
check(reloaded.count() == 6, "store holds site + name + 4 decoy slots")
check(try reloaded.find(key: key, query: "Bank").map { "\($0.site) \($0.password)" } == ["bank.com hunter2"], "bare site name finds the login and its site")
check(try reloaded.get(key: key, host: "www.bank.com") == [Credential(username: "alice", password: "hunter2")],
      "quick lookup finds the login via the platform key")
check(try reloaded.get(key: key, host: "other.org").isEmpty, "unknown site returns nothing")
check(key.uses == 5, "a save costs two key uses, each lookup one (got \(key.uses))")
check(try reloaded.get(key: SoftwareKey(), host: "bank.com").isEmpty, "another device's key finds nothing")
check(String(decoding: try store.toBytes(), as: UTF8.self).contains("bank") == false, "store file has no host names")

do {
    _ = try reloaded.get(key: CancelledKey(), host: "bank.com")
    check(false, "cancelled biometric must fail")
} catch VultiError.DeviceKey(let message) {
    check(message.contains("user cancelled"), "cancelled biometric surfaces as DeviceKey error")
}
check(try normalizeHost(host: "A.B.Bank.co.uk") == "bank.co.uk", "host normalisation matches the core")

// --- pairing and encrypted sessions through platform identity keys ---
// Production swaps P256.Signing.PrivateKey for SecureEnclave.P256.Signing.PrivateKey.
final class SoftwareIdentityKey: IdentityKeyProvider, @unchecked Sendable {
    private let key = P256.Signing.PrivateKey()
    func publicKey() throws -> Data { key.publicKey.x963Representation }
    func sign(message: Data) throws -> Data { try key.signature(for: message).derRepresentation }
    // The ML-DSA half: a seed the app keeps wrapped beside the hardware key.
    private let seed = newPqIdentitySeed()
    func pqSeed() throws -> Data { seed }
}

let macId = SoftwareIdentityKey(), phoneId = SoftwareIdentityKey(), strangerId = SoftwareIdentityKey()

// First pairing: Mac shows a QR, phone scans it.
let pairInit = try SessionInitiator(purpose: .pair, identity: macId)
let info = try readOffer(qr: pairInit.qr())
check(try info.purpose == .pair && info.identity == macId.publicKey(), "phone reads who is asking and why from the QR")
let pairResp = try SessionResponder(qr: pairInit.qr(), identity: phoneId, allowedPeers: nil)
let pairDone = try pairInit.finish(response: pairResp.response(), allowedPeers: nil)
let macSide = pairDone.session
let phoneSide = try pairResp.complete(finishMessage: pairDone.finishMessage)
check(macSide.confirmationCode() == phoneSide.confirmationCode() && macSide.confirmationCode().count == 6,
      "both devices show the same 6-digit code")
check(try macSide.peerIdentity() == ownIdentity(identity: phoneId) && phoneSide.peerIdentity() == ownIdentity(identity: macId)
      && macSide.peerIdentity().count == 65 + 1952 && macSide.peerIdentity().prefix(65) == phoneId.publicKey(),
      "each side learns the other's identity: P-256, then ML-DSA")

// A real secret (a setup share) crosses the session.
let secretShare = try sessions[0].shareFor(recipient: 2)
let wire = try macSide.seal(plaintext: secretShare)
check(try wire != secretShare && phoneSide.open(ciphertext: wire) == secretShare, "share travels encrypted and arrives intact")
do {
    _ = try phoneSide.open(ciphertext: wire)
    check(false, "replay must fail")
} catch {
    check(true, "replayed message is rejected")
}
do {
    _ = try pairInit.finish(response: pairResp.response(), allowedPeers: nil)
    check(false, "QR must be single use")
} catch {
    check(true, "a QR session cannot be finished twice")
}

// Later unlock session: both sides pin each other.
let pinnedMac = [try ownIdentity(identity: macId)], pinnedPhone = [try ownIdentity(identity: phoneId)]
let unlockInit = try SessionInitiator(purpose: .unlock, identity: macId)
let unlockResp = try SessionResponder(qr: unlockInit.qr(), identity: phoneId, allowedPeers: pinnedMac)
let unlockDone = try unlockInit.finish(response: unlockResp.response(), allowedPeers: pinnedPhone)
let phoneUnlock = try unlockResp.complete(finishMessage: unlockDone.finishMessage)
// The phone's partial unlock goes back to the Mac inside the session.
let partialWire = try phoneUnlock.seal(plaintext: try fresh[1].partialUnlock(challenge: challenge))
let phonePartial = try unlockDone.session.open(ciphertext: partialWire)
let viaSession = try vault.unlock(publicShares: try fresh[0].publicShares(),
                                  partials: [try fresh[0].partialUnlock(challenge: challenge), phonePartial])
check(try viaSession.openEntry(sealed: sealed) == entry, "Mac unlocks using the phone's partial sent over the session")

do {
    _ = try SessionResponder(qr: try SessionInitiator(purpose: .unlock, identity: strangerId).qr(),
                             identity: phoneId, allowedPeers: pinnedMac)
    check(false, "unknown initiator must be refused")
} catch VultiError.UnknownDevice {
    check(true, "phone refuses a QR from an unpinned device")
}
do {
    let i = try SessionInitiator(purpose: .unlock, identity: macId)
    let r = try SessionResponder(qr: i.qr(), identity: strangerId, allowedPeers: nil)
    _ = try i.finish(response: r.response(), allowedPeers: pinnedPhone)
    check(false, "unknown responder must be refused")
} catch VultiError.UnknownDevice {
    check(true, "Mac refuses an answer from an unpinned device")
}

let roster: [UInt8: Data] = [1: try ownIdentity(identity: macId), 2: try ownIdentity(identity: phoneId), 3: try ownIdentity(identity: strangerId)]
let fp = try rosterFingerprint(devices: roster, vaultPublicKey: fresh[0].vaultPublicKey())
check(try fp == rosterFingerprint(devices: roster, vaultPublicKey: fresh[2].vaultPublicKey()) && fp.count == 9,
      "devices compute the same setup fingerprint (\(fp))")

// --- sync and merge: Mac and phone each keep a log ---
func login(_ id: String, _ host: String, _ user: String, _ pw: String, _ at: UInt64, deleted: Bool = false) -> Entry {
    Entry(id: id, host: host, username: user, password: pw, notes: "", quick: true, createdAt: at, updatedAt: at, deleted: deleted)
}
/// Both directions, with every message crossing the encrypted session.
func syncLogs(_ a: VaultLog, _ sa: SecureSession, _ b: VaultLog, _ sb: SecureSession) throws {
    let summaryA = try sb.open(ciphertext: sa.seal(plaintext: a.summary()))
    let summaryB = try sa.open(ciphertext: sb.seal(plaintext: b.summary()))
    _ = try a.apply(vault: vault, delta: sa.open(ciphertext: sb.seal(plaintext: b.deltaFor(theirSummary: summaryA))))
    _ = try b.apply(vault: vault, delta: sb.open(ciphertext: sa.seal(plaintext: a.deltaFor(theirSummary: summaryB))))
}
let macLog = VaultLog(), phoneLog = VaultLog()
let now: UInt64 = 1000
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: login("aaa", "bank.com", "alice", "old-pw", 10)))
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: login("bbb", "mail.example", "alice", "mail-pw", 10)))
try syncLogs(macLog, unlockDone.session, phoneLog, phoneUnlock)
check(phoneLog.count() == 2, "locked phone receives the Mac's records")
check(!String(decoding: try phoneLog.toBytes(), as: UTF8.self).contains("bank"), "log file has no readable hosts")

// Phone, locked, saves a changed bank password and a brand-new login.
phoneLog.add(sealed: try vault.sealEntry(entry: login("zzz", "login.bank.com", "alice", "new-pw", 30)))
phoneLog.add(sealed: try vault.sealEntry(entry: login("yyy", "shop.example", "alice", "shop-pw", 31)))
try syncLogs(macLog, unlockDone.session, phoneLog, phoneUnlock)
let held = try viaSession.reconcile(vault: vault, log: macLog, now: now)
check(held.accepted == 1 && held.entries.count == 3, "a locked save for a new site becomes an entry")
check(held.pending.count == 1 && held.pending[0].matches == ["aaa"] &&
      held.entries.first { $0.id == "aaa" }?.password == "old-pw",
      "a locked save for an existing login changes nothing until confirmed")
try viaSession.resolve(vault: vault, log: macLog, record: held.pending[0].record,
                       resolution: .update(entryId: "aaa"), now: now)
let contents = try viaSession.reconcile(vault: vault, log: macLog, now: now)
check(contents.pending.isEmpty && contents.entries.first { $0.id == "aaa" }?.password == "new-pw" &&
      contents.entries.first { $0.id == "aaa" }?.host == "bank.com", "confirming it updates only the password")

// A locked device tries to delete an entry by id: dropped.
phoneLog.add(sealed: try vault.sealEntry(entry: login("aaa", "", "", "", 99_999, deleted: true)))
try syncLogs(macLog, unlockDone.session, phoneLog, phoneUnlock)
let afterForgery = try viaSession.reconcile(vault: vault, log: macLog, now: now)
check(afterForgery.dropped == 1 && afterForgery.entries.contains { $0.id == "aaa" }, "a locked device cannot delete an entry")

// Unlocked Mac deletes two entries; the locked phone follows after sync.
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: login("bbb", "", "", "", 40, deleted: true)))
let shopId = afterForgery.entries.first { $0.host == "shop.example" }!.id
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: login(shopId, "", "", "", now + 1, deleted: true)))
let afterDelete = try viaSession.reconcile(vault: vault, log: macLog, now: now)
check(afterDelete.entries.map(\.host) == ["bank.com"], "an unlocked delete removes the entry")
try syncLogs(macLog, unlockDone.session, phoneLog, phoneUnlock)
check(try phoneLog.toBytes() == macLog.toBytes(), "phone and Mac logs converge to identical files")

// Quick store rebuilt from the unlocked vault.
let rebuiltKey = SoftwareKey()
let rebuilt = try QuickStore.rebuild(key: rebuiltKey, entries: afterDelete.entries, decoys: 2)
check(rebuilt.count() == 16 && rebuiltKey.uses == 1 && quickKeyOperations(entries: afterDelete.entries) == 1,
      "quick store rebuilt: site, name and decoys to 16 slots, one key use per site name")
check(try rebuilt.get(key: rebuiltKey, host: "bank.com") == [Credential(username: "alice", password: "new-pw")],
      "rebuilt quick store serves the merged login")
check(try rebuilt.get(key: rebuiltKey, host: "mail.example").isEmpty, "deleted site is gone from the quick store")

// A file: sealed into a blob, its entry saved by the unlocked session.
let fileData = Data("%PDF-1.7 passport".utf8)
let sealedFile = try sealFile(plaintext: fileData)
let fileRef = FileRef(label: "passport", name: "passport.pdf", mime: "application/pdf", size: UInt64(fileData.count),
                      blob: sealedFile.blobId, key: sealedFile.key)
let fileEntry = Entry(id: "file1", host: "", username: "", password: "", notes: "", quick: false,
                      createdAt: now, updatedAt: now, deleted: false, file: fileRef)
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: fileEntry))
let withFile = try viaSession.reconcile(vault: vault, log: macLog, now: now)
check(withFile.blobs == [sealedFile.blobId] && withFile.goneBlobs.isEmpty, "reconcile lists the blob of a file entry")
check(fileBlobId(blob: sealedFile.blob) == sealedFile.blobId && isFileBlobId(id: sealedFile.blobId) && !isFileBlobId(id: "../x"),
      "a blob is named by its hash")
let stored = withFile.entries.first { $0.id == "file1" }!.file!
check(try openFile(file: stored, blob: sealedFile.blob) == fileData, "the entry opens its blob")
check((try? openFile(file: stored, blob: sealedFile.blob.dropLast() + [0])) == nil, "a changed blob does not open")
var goneEntry = fileEntry
goneEntry.deleted = true
goneEntry.updatedAt = now + 1
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: goneEntry))
check(try viaSession.reconcile(vault: vault, log: macLog, now: now).goneBlobs == [sealedFile.blobId], "a deleted file names its blob")
check(maxFileSize() == 16 * 1024 * 1024 && maxBlobSize() == maxFileSize() + 40, "size limits")

// Sharing: the owner marks a login and seals a package to a member's key.
let memberKey = SoftwareKey()
let memberPublic = memberKey.key.publicKey.x963Representation
let sharedLogin = Entry(id: "s1", host: "shop.example", username: "kim", password: "pw-shop", notes: "private note", quick: true,
                        createdAt: now, updatedAt: now + 5, deleted: false)
let notShared = Entry(id: "s2", host: "bank.example", username: "kim", password: "pw-bank", notes: "", quick: true,
                      createdAt: now, updatedAt: now + 5, deleted: false)
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: sharedLogin))
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: notShared))
let member = SharedMember(id: "m1", name: "Kim's phone", kind: "phone", key: memberPublic, identity: Data([4, 1]), uid: 0, addedAt: now)
let sharedState = SharedState(all: false, ids: ["s1", "gone"], members: [member], createdAt: now, updatedAt: now + 5)
macLog.add(sealed: try viaSession.sealEntry(vault: vault, entry: try sharedEntry(state: sharedState)))
let withShared = try viaSession.reconcile(vault: vault, log: macLog, now: now)
let gotShared = withShared.shared
check(gotShared?.all == false && gotShared?.ids == sharedState.ids && gotShared?.members == [member]
      && gotShared?.createdAt == now && gotShared?.updatedAt == now + 5 && gotShared?.base.isEmpty == false,
      "the sharing record round-trips through the vault")
check(!withShared.entries.contains { $0.id == "vulti-shared" }, "the sharing record is never an entry")
let toSend = sharedLogins(state: withShared.shared!, entries: withShared.entries)
check(toSend.map(\.id) == ["s1"], "only marked logins are shared")
var everything = sharedState
everything.all = true
check(Set(sharedLogins(state: everything, entries: withShared.entries).map(\.id)).isSuperset(of: ["s1", "s2"]), "share all shares every login")
let package = SharePackage(vault: try vault.toBytes(), roster: [1: Data([4, 9])], from: "Test Mac", member: "m1", seq: now + 9, logins: toSend)
let sealedPackage = try sealSharePackage(memberKey: memberPublic, package: package)
let before = memberKey.uses
let opened = try openSharePackage(key: memberKey, ownKey: memberPublic, sealed: sealedPackage)
check(memberKey.uses == before + 1, "opening a package is one key operation")
let vaultBytes = try vault.toBytes()
check(opened.from == "Test Mac" && opened.member == "m1" && opened.seq == now + 9 && opened.roster == [1: Data([4, 9])]
      && opened.vault == vaultBytes, "the package says who shared it and carries the public vault")
check(opened.logins.count == 1 && opened.logins[0].host == "shop.example" && opened.logins[0].password == "pw-shop"
      && opened.logins[0].notes == "private note" && opened.logins[0].quick, "the member gets the login with its notes")
check((try? openSharePackage(key: SoftwareKey(), ownKey: memberPublic, sealed: sealedPackage)) == nil, "another device cannot open it")
// An unsynced note: what a locked device keeps beside a queued save.
let unsyncedNote = UnsyncedNote(site: "shop.example", username: "kim", kind: "add", at: now)
let sealedNote = try sealUnsyncedNote(deviceKey: memberPublic, note: unsyncedNote)
check(try openUnsyncedNote(key: memberKey, ownKey: memberPublic, sealed: sealedNote) == unsyncedNote, "an unsynced note opens on its device")
check((try? openUnsyncedNote(key: memberKey, ownKey: memberPublic, sealed: sealedPackage)) == nil
      && (try? openSharePackage(key: memberKey, ownKey: memberPublic, sealed: sealedNote)) == nil,
      "a share package is not a note, and a note is not a share package")
let memberStore = try QuickStore.rebuild(key: memberKey, entries: opened.logins, decoys: 0)
let shopFound = try memberStore.get(key: memberKey, host: "shop.example").map(\.password)
let bankFound = try memberStore.get(key: memberKey, host: "bank.example")
check(shopFound == ["pw-shop"] && bankFound.isEmpty, "the member looks up shared logins only")
// Sharing anything: a card and a file by their kinds' switches; the member
// finds both, the card without its CVV and PIN, the file with its key.
let shBlob = try sealFile(plaintext: Data("deed".utf8))
let shCard = Entry(id: "c1", host: "", username: "", password: "", notes: "", quick: false, createdAt: now, updatedAt: now, deleted: false,
                   item: Item(kind: "card", title: "Visa", fields: ["cardholder": "Kim", "number": "4111111111111111", "expiry": "12/30", "cvv": "737", "pin": "9876"]))
let shFile = Entry(id: "f1", host: "", username: "", password: "", notes: "", quick: false, createdAt: now, updatedAt: now, deleted: false,
                   file: FileRef(label: "Deed", name: "deed.pdf", mime: "application/pdf", size: 4, blob: shBlob.blobId, key: shBlob.key))
let shEntries = [sharedLogin, shCard, shFile]
check(shareKinds().map(\.kind) == ["login", "note", "card", "identity", "wifi", "secret", "ssh", "file"], "the kinds that can be shared, in order")
check(shareableKinds(entries: shEntries) == ["s1": "login", "c1": "card", "f1": "file"], "each entry's share kind")
var byKind = sharedState
byKind.kinds = ["card", "file"]
check(byKind.codes && sharedState.kinds.isEmpty, "a state built the old way shares no kinds")
let shSent = sharedLogins(state: byKind, entries: shEntries)
check(shSent.map(\.id) == ["c1", "f1", "s1"] && shSent[0].item?.fields.keys.sorted() == ["cardholder", "expiry", "number"],
      "a card goes without its CVV and PIN")
check(sharedBlobs(state: byKind, entries: shEntries) == [shBlob.blobId] && sharedBlobs(state: sharedState, entries: shEntries).isEmpty,
      "the shared files' blobs")
check(sharedDigest(state: byKind, entries: shEntries) != sharedDigest(state: sharedState, entries: shEntries), "sharing a kind is a change for members")
let shOpened = try openSharePackage(key: memberKey, ownKey: memberPublic, sealed: try sealSharePackage(memberKey: memberPublic, package:
    SharePackage(vault: try vault.toBytes(), roster: [:], from: "Test Mac", member: "m1", seq: now + 10, logins: shSent))).logins
let shStore = try QuickStore.rebuild(key: memberKey, entries: shOpened, decoys: 0)
let shFoundCard = try shStore.findWithFiles(key: memberKey, query: "visa")
check(shFoundCard.count == 1 && shFoundCard[0].card?.number == "4111111111111111" && shFoundCard[0].totp == nil && shFoundCard[0].id == "c1",
      "the member's Get finds the shared card")
let shFoundFile = try shStore.findWithFiles(key: memberKey, query: "deed")
check(shFoundFile.count == 1 && shFoundFile[0].file == "deed.pdf" && shFoundFile[0].id == "f1", "the member's Get finds the shared file")
check(try openFile(file: shFoundFile[0].fileRef!, blob: shBlob.blob) == Data("deed".utf8), "and opens it with the reference it was given")
let ownFile = try QuickStore.rebuild(key: memberKey, entries: shEntries, decoys: 0).findWithFiles(key: memberKey, query: "deed")
check(ownFile.count == 1 && ownFile[0].fileRef == nil, "a vault's own store never holds a file's key")
// The member saves a login; the owner knows its id before accepting it.
let memberSave = try Vault.fromBytes(bytes: opened.vault).sealEntry(entry: Entry(
    id: "x", host: "new.example", username: "kim", password: "pw-new", notes: "", quick: true, createdAt: now, updatedAt: now, deleted: false))
let willBe = viaSession.acceptedIdOf(sealed: memberSave)
macLog.add(sealed: memberSave)
check(try viaSession.reconcile(vault: vault, log: macLog, now: now).entries.contains { $0.id == willBe && $0.host == "new.example" },
      "a member's save becomes an entry with the id known in advance")
check((try readOffer(qr: try SessionInitiator(purpose: .share, identity: SoftwareIdentityKey()).qr())).purpose == .share, "a share QR says share")
// Passkeys: made for a site, kept in an entry, found and used while locked.
let pk = try passkeyCreate(rpId: "Login.Example.com", userHandle: Data("u1".utf8), userName: "jo", userDisplayName: "Jo", now: now)
let cdh = Data(repeating: 7, count: 32)
let reg = try passkeyRegister(passkey: pk, clientDataHash: cdh)
check(pk.rpId == "login.example.com" && reg.credentialId == pk.credentialId && reg.attestationObject.count > reg.authenticatorData.count
      && reg.authenticatorData[32] == 0x5d && passkeyAaguid().count == 16, "a passkey registers with attested data")
let pkEntry = Entry(id: "pk", host: pk.rpId, username: pk.userName, password: "", notes: "", quick: true,
                    createdAt: now, updatedAt: now, deleted: false, passkey: pk)
let pkKey = SoftwareKey()
let pkStore = try QuickStore.rebuild(key: pkKey, entries: [pkEntry], decoys: 0)
let usable = try pkStore.passkeys(key: pkKey, rpId: "login.example.com", allow: [])
let signed = try passkeyAssert(passkey: usable[0], clientDataHash: cdh)
check(usable == [pk] && signed.userHandle == Data("u1".utf8) && signed.authenticatorData.count == 37 && signed.signature.first == 0x30,
      "a locked device finds the passkey for its rpId and signs")
check(try pkStore.passkeys(key: pkKey, rpId: "example.com", allow: []).isEmpty, "never for another rpId")
check(passkeyIdentities(entries: [pkEntry]).map(\.rpId) == ["login.example.com"], "the passkey is listed with the system")
check(base64url(data: Data("foo".utf8)) == "Zm9v", "base64url")

// Importing one-time codes from authenticator apps.
let gaURI = "otpauth-migration://offline?data=CjUKCkhlbGxvId6tvu8SF0dpdEh1YjpvY3RvQGV4YW1wbGUuY29tGgZHaXRIdWIgASgBMAI4AAopChQxMjM0NTY3ODkwMTIzNDU2Nzg5MBIHQmFuazpqbxoAIAIoAjACOAAKLQoOY291bnRlci1zZWNyZXQSCk9sZCBWUE46bWUaB09sZCBWUE4gASgBMAE4BxABGAIgACiSIQ%3D%3D"
check(isCodeTransfer(text: gaURI) && !isCodeTransfer(text: "otpauth://totp/x"), "a transfer code is recognised")
let ga = try parseCodeTransfer(uri: gaURI)
check(ga.codes.count == 2 && ga.batchSize == 2 && ga.batchIndex == 0 && ga.batchId == 4242
      && ga.codes[0].issuer == "GitHub" && ga.codes[0].secret == "JBSWY3DPEHPK3PXP"
      && ga.skipped.count == 1 && ga.skipped[0].reason == .counter, "a Google transfer code decodes, HOTP skipped")
let aegis = Data("""
{"version":1,"header":{"slots":null,"params":null},"db":{"version":3,"entries":[
 {"type":"totp","name":"octo@example.com","issuer":"GitHub","info":{"secret":"JBSWY3DPEHPK3PXP","algo":"SHA1","digits":6,"period":30}}]}}
""".utf8)
check(try parseCodeExport(data: aegis).codes.first?.issuer == "GitHub", "an Aegis export reads")
do { _ = try parseCodeExport(data: Data(#"{"services":[],"reference":"x"}"#.utf8)); check(false, "encrypted export should throw") }
catch { check(true, "an encrypted export is refused") }
let placements = planCodeImport(
    entries: [Entry(id: "gh", host: "github.com", username: "octo@example.com", password: "p", notes: "", quick: true, createdAt: now, updatedAt: now, deleted: false)],
    codes: ga.codes)
check(placements.first == .attach(entryId: "gh"), "a code attaches to its login")
print("all checks passed")
