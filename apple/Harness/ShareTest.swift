// Sharing (docs/APP-PROTOCOL.md "Sharing"), driven with the real engines:
// phones over the loopback `share` session, Mac accounts through a temp
// shared folder whose file owners are simulated (everything in a test runs
// as one user). Logins, then every other kind by its switch and one by one,
// and a shared file's blob reaching a member.
import CryptoKit
import Foundation
import Network

/// Stands in other accounts as the owners of files in the shared folder.
final class TestOwners: FileOwners, @unchecked Sendable {
    private let lock = NSLock()
    private var table: [String: UInt32] = [:]
    func owner(of url: URL, reported: UInt32) -> UInt32 { lock.withLock { table[url.path] } ?? reported }
    func created(_ url: URL, by uid: UInt32) { set(url, uid) }
    func set(_ url: URL, _ uid: UInt32) { lock.withLock { table[url.path] = uid } }
}

enum ShareTest {
    struct Scan {
        let host: Result<ShareHost.Shared, Error>
        let guest: Result<ShareGuest.Outcome, Error>
        /// What the owner was asked ("Share with <name>?"), if anything.
        let asked: String?
        /// The other phone's progress, as the owner's picture shows it.
        let sent: [ShareSending]
    }

    static func result<T>(_ t: Task<T, Error>) async -> Result<T, Error> {
        do { return .success(try await t.value) } catch { return .failure(error) }
    }

    static func shareError<T>(_ r: Result<T, Error>) -> ShareError? {
        if case .failure(let e) = r { return e as? ShareError }
        return nil
    }

    /// The owner shows the share QR; `member` scans it.
    static func scan(_ owner: UnlockedDevice, identity: IdentityKeyProvider, from: String = "Test Mac",
                     _ member: Device, answer: Bool = true, qr override: String? = nil,
                     quickKey: SoftwareQuickKey? = nil) async throws -> Scan {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        defer { server.stop() }
        let shown = OneShot<String>()
        let asked = Box<String>()
        let sent = Box<[ShareSending]>()
        let h = Task {
            try await ShareHost.run(server: server, identity: identity, device: owner, from: from,
                                    showQR: { shown.resolve($0) },
                                    progress: { p in sent.value = (sent.value ?? []) + [p] },
                                    ask: { asked.value = $0; return answer })
        }
        let qr = try await shown.wait()
        let grant = AuthGrant(context: nil)
        let key = quickKey ?? member.key
        let g = Task {
            try await ShareGuest.run(qr: override ?? qr, identity: member.identity, name: member.name,
                                     locator: FixedHosts(hosts: [("decoy", ep(decoyPort)), ("owner", ep(p))]),
                                     main: member.store.main, quick: member.quick, key: key.provider(grant),
                                     ownKey: try key.publicKey(), grant: grant, blobs: member.store.memberBlobs)
        }
        let gr = await result(g)
        // A guest that never connected leaves the QR waiting.
        // (Awaiting a Task's value ignores cancellation, so cancel the host
        // task itself rather than wrapping the wait in withTimeout.)
        var stop: Task<Void, Never>?
        if case .failure = gr {
            stop = Task { try? await Task.sleep(nanoseconds: 3_000_000_000); h.cancel() }
        }
        let hr = await result(h)
        stop?.cancel()
        return Scan(host: hr, guest: gr, asked: asked.value, sent: sent.value ?? [])
    }

    /// A home Get, then its rebuild of what arrived (it answers first).
    static func found(_ d: Device, _ site: String) async throws -> [FoundLogin] {
        let r = try await d.quick.find(site: site) ?? []
        await d.quick.settled()
        return r
    }

    /// A home Get by name (items and files too), then its rebuild.
    static func get(_ d: Device, _ name: String) async throws -> [FoundLogin] {
        let r = try await d.quick.findWithFiles(site: name) ?? []
        await d.quick.settled()
        return r
    }

    /// What a phone member opens a shared file with.
    static func files(_ d: Device) -> MemberFiles { MemberFiles(member: d.store.member, blobs: d.store.memberBlobs) }

    /// The shared file of the tests that follow (over 1 MiB: five pieces).
    nonisolated(unsafe) static var deed = Data()

    /// A member's session played by hand: after the package it asks for
    /// `ids` with `blob_want`. Returns the ids answered `blob_none`, the
    /// blobs that came whole, and the package message's `blobs`.
    static func want(_ ids: [Any], from owner: UnlockedDevice, identity: IdentityKeyProvider,
                     as member: Device) async throws -> (none: [String], got: [String: Data], named: [String]) {
        let server = try HostServer(bonjourName: nil, loopbackOnly: true)
        let p = try await server.start()
        defer { server.stop() }
        let shown = OneShot<String>()
        let h = Task {
            try await ShareHost.run(server: server, identity: identity, device: owner, from: "Test Mac",
                                    showQR: { shown.resolve($0) }, ask: { _ in false })
        }
        let qr = try await shown.wait()
        let info = try readOffer(qr: qr)
        let responder = try SessionResponder(qr: qr, identity: member.identity, allowedPeers: nil)
        let ch = try await HostConnector.connect(locator: FixedHosts(hosts: [("owner", ep(p))]), sid: info.sessionId,
                                                 response: responder.response(),
                                                 complete: { try responder.complete(finishMessage: $0) })
        let ship = member.store.member.membership()!
        try ch.send(["t": "share_hello", "name": member.name, "key": Wire.b64(ship.key), "member": ship.member,
                     "mark": ship.mark, "holds": "", "seq": ship.seq, "saves": [String](), "notes": [String]()])
        let pkg = try await withTimeout(10) { try await ch.next("share_package") }
        try ch.send(["t": "blob_want", "ids": ids])
        var none: [String] = [], got: [String: Data] = [:], parts: [String: Data] = [:]
        while none.count + got.count < ids.count {
            let m = try await withTimeout(20) { try await ch.next { $0.t == "blob" || $0.t == "blob_none" } }
            let id = m["id"] as? String ?? ""
            if m.t == "blob_none" { none.append(id); continue }
            parts[id, default: Data()].append(try m.bytes("data"))
            if m["last"] as? Bool == true { got[id] = parts[id] }
        }
        try ch.send(["t": "share_done"])
        ch.closeSoon()
        _ = await result(h)
        return (none, got, (pkg["blobs"] as? [String]) ?? [])
    }

    /// Every kind by its switch, then one by one; a shared file's blob.
    /// Leaves the six entries marked, so the file stays shared for what follows.
    static func kinds(_ pair: Pair, _ m1: Device) async throws {
        print("-- sharing: cards, IDs, Wi-Fi, SSH keys, notes and files")
        let owner = pair.host
        check(shareKinds().map(\.kind) == ["login", "note", "card", "identity", "wifi", "secret", "ssh", "file"]
              && shareKinds().map(\.plural) == ["Logins", "Notes", "Cards", "IDs", "Wi-Fi", "Secret keys", "SSH keys", "Files"],
              "the kinds, in the Sharing pane's order: \(shareKinds().map(\.plural))")
        let card = Items.new(kind: "card", title: "Sharevisa", fields: ["cardholder": "A Smith", "number": "4111 1111 1111 1111",
                                                                      "expiry": "08/29", "cvv": "123", "pin": "0000"], notes: "travel")
        let idDoc = Items.new(kind: "identity", title: "", fields: ["document": "Sharelicence", "name": "Alice Smith", "number": "DL1"], notes: "")
        let wifi = Items.new(kind: "wifi", title: "", fields: ["ssid": "Sharenet", "password": "wifi-pw"], notes: "")
        let ssh = Items.new(kind: "ssh", title: "Sharekey", fields: ["private_key": "-----BEGIN OPENSSH PRIVATE KEY-----\nb3Bl\n",
                                                                    "public_key": "ssh-ed25519 AAAA share", "passphrase": "hunter2"], notes: "")
        let note = Items.new(kind: "note", title: "Sharenote", fields: [:], notes: "12-34-56")
        let items = [card, idDoc, wifi, ssh, note]
        try await owner.saveAll(items)
        deed = FilesTest.randomBytes(1_200_000)
        let fileA = try await owner.addFile(deed, name: "deed.pdf", mime: "application/pdf", label: "Sharedeed", notes: "")
        let fileB = try await owner.addFile(Data("kept private".utf8), name: "secret.txt", mime: "text/plain", label: "Sharesecret", notes: "")
        let blobA = fileA.file!.blob, blobB = fileB.file!.blob
        let names = ["sharevisa", "sharelicence", "sharenet", "sharekey", "sharenote", "sharedeed"]
        let c0 = await owner.session.contents
        let can = shareableKinds(entries: c0.entries)
        check(items.allSatisfy { can[$0.id] == $0.item!.kind } && can[fileA.id] == "file" && can[fileB.id] == "file"
              && c0.entries.filter { $0.password.isEmpty && $0.item == nil && $0.file == nil }.allSatisfy { can[$0.id] == nil },
              "every item and file can be shared, as its kind; a login without a password cannot")
        check(ShareOps.blobs(c0).isEmpty && ShareOps.logins(c0).allSatisfy { $0.item == nil && $0.file == nil },
              "nothing of them is shared before it is chosen")
        func rows() async -> [String: String] {
            Dictionary(uniqueKeysWithValues: ShareOps.rows(await owner.session.contents).map { ($0.id, $0.count) })
        }
        let r0 = await rows()
        let fileBlobs = ShareOps.rows(c0).first { $0.id == "file" }?.entries.compactMap { $0.file?.blob }.sorted() ?? []
        let fileCount = fileBlobs.count
        check(r0["card"] == "0 of 1 shared" && r0["file"] == "0 of \(fileCount) shared" && r0["note"] == "0 of 1 shared"
              && fileCount >= 2 && fileBlobs.contains(blobA) && fileBlobs.contains(blobB),
              "the pane counts each kind: \(r0)")

        // By kind: Everything.
        let idsBefore = ShareOps.state(c0).ids
        try await owner.setShareEverything(true)
        let c1 = await owner.session.contents, s1 = ShareOps.state(c1)
        check(s1.all && Set(s1.kinds) == Set(ShareOps.otherKinds) && ShareOps.everything(s1) && s1.ids == idsBefore,
              "Everything turns every kind on and leaves the marked entries alone")
        check(ShareOps.blobs(c1) == fileBlobs, "sharedBlobs names every file's blob")
        let r1 = await rows()
        check(r1["card"] == "1 of 1 shared" && r1["file"] == "\(fileCount) of \(fileCount) shared" && r1["login"]?.hasPrefix("0 of") == false,
              "with Everything on each kind is shared whole: \(r1)")
        let all = try await scan(owner, identity: mac.identity, m1)
        if case .success = all.guest {} else { check(false, "update after Everything (\(all.guest))") }
        check(all.sent.contains { $0.files && $0.done == fileCount && $0.total == fileCount },
              "the owner's picture goes on with the files (\"Sending files to \(m1.name)\"): \(all.sent.filter(\.files).map { "\($0.done)/\($0.total)" })")
        var got: [String: [FoundLogin]] = [:]
        for n in names + ["sharesecret"] { got[n] = try await get(m1, n) }
        let everyLogin = try await found(m1, "bank").count
        check(names.allSatisfy { got[$0]?.count == 1 && got[$0]![0].shared } && got["sharesecret"]?.count == 1
              && everyLogin >= 1,
              "by kind: the member's Get finds the card, ID, Wi-Fi network, SSH key, note, both files and every login")
        check(m1.store.memberBlobs.all == fileBlobs && m1.store.blobs.all.isEmpty,
              "every shared blob came on the share session, into member/blobs and not the device's own blob store")
        let viaKind = try files(m1).open(got["sharedeed"]![0].fileRef!)
        check(viaKind == deed, "the member opens a 1.2 MB shared file (five pieces) to the same bytes, with no unlock")

        // Everything off: nothing of them is shared, and the blobs go.
        try await owner.setShareEverything(false)
        let s2 = ShareOps.state(await owner.session.contents)
        check(!s2.all && s2.kinds.isEmpty && s2.ids == idsBefore, "Everything off turns them all off; the marked entries stay")
        _ = try await scan(owner, identity: mac.identity, m1)
        var left = 0
        for n in names + ["sharesecret"] { left += try await get(m1, n).count }
        left += try await found(m1, "bank").count
        let stillA = try await found(m1, "share-a.example").count
        check(left == 0 && stillA == 1, "the next package leaves them out; the logins marked one by one are back")
        check(m1.store.memberBlobs.all.isEmpty, "a file no longer shared: the member deletes its blob when it accepts the next package")

        // One by one.
        for e in items + [fileA] { try await owner.setShared(e.id, true) }
        let c3 = await owner.session.contents
        let cut = ShareOps.logins(c3)
        let sCard = cut.first { $0.id == card.id }, sSsh = cut.first { $0.id == ssh.id }, sFile = cut.first { $0.id == fileA.id }
        check(sCard?.item?.fields.keys.sorted() == ["cardholder", "expiry", "number"] && sCard?.totp == nil && sCard?.notes == ""
              && sSsh?.item?.fields.keys.sorted() == ["public_key"],
              "what is shared of a card is its name, holder, number and expiry (no CVV, no PIN); of an SSH key its public key")
        check(sFile?.file?.key == fileA.file!.key && sFile?.file?.folder == "" && ShareOps.blobs(c3) == [blobA],
              "a shared file goes with its key; only its blob is in sharedBlobs")
        let one = try await scan(owner, identity: mac.identity, m1)
        if case .success = one.guest {} else { check(false, "update after marking (\(one.guest))") }
        for n in names + ["sharesecret", "card", "wifi", "ssh"] { got[n] = try await get(m1, n) }
        check(names.allSatisfy { got[$0]?.count == 1 && got[$0]![0].shared } && got["sharesecret"]!.isEmpty,
              "one by one: the member's Get finds each marked entry, and not the file that is not shared")
        let fCard = got["sharevisa"]![0], fSsh = got["sharekey"]![0], fWifi = got["sharenet"]![0], fFile = got["sharedeed"]![0]
        check(fCard.card?.number.filter(\.isNumber) == "4111111111111111" && fCard.card?.holder == "A Smith" && fCard.card?.expiry == "08/29"
              && fCard.totp == nil && fCard.item?.fields["cvv"] == nil && fCard.item?.fields["pin"] == nil && fCard.id == card.id,
              "a shared card: holder, number and expiry, no CVV (no piece of it) and no PIN")
        check(fSsh.item?.fields["public_key"] == "ssh-ed25519 AAAA share" && fSsh.item?.fields["private_key"] == nil
              && fSsh.item?.fields["passphrase"] == nil && fWifi.item?.fields["password"] == "wifi-pw"
              && got["sharenote"]![0].notes == "12-34-56" && got["sharelicence"]![0].item?.kind == "identity",
              "a shared SSH key is its public key only; the Wi-Fi password, the note's text and the ID arrive")
        check(got["card"]!.contains { $0.id == card.id } && got["wifi"]!.contains { $0.id == wifi.id }
              && got["ssh"]!.contains { $0.id == ssh.id }, "each is found by its kind's word too")
        check(fFile.file == "deed.pdf" && fFile.fileRef?.blob == blobA && fFile.fileRef?.size == UInt64(deed.count) && fFile.id == fileA.id,
              "a shared file is found by its label, with its whole reference")
        check(m1.store.memberBlobs.all == [blobA], "its blob came again, alone")
        check(try files(m1).open(fFile.fileRef!) == deed, "and opens to the same bytes")
        let mine = try QuickStore.rebuild(key: mac.key.provider(AuthGrant(context: nil)), entries: c3.entries, decoys: 0)
        check(try mine.findWithFiles(key: mac.key.provider(AuthGrant(context: nil)), query: "sharedeed").allSatisfy { $0.fileRef == nil },
              "a vault's own quick store still holds a file's label and name only (no key)")
        let sites = try MemberOps.sites(member: m1.store.member, key: m1.key.provider(AuthGrant(context: nil))) ?? []
        check(Array(sites.suffix(6)) == ["Sharenote", "Sharevisa", "Alice Sharelicence", "Sharenet", "Sharekey", "Sharedeed"],
              "\"with me\" lists the sites, then the note, card, ID, Wi-Fi network, SSH key and file by name: \(sites.suffix(6))")

        // A member is given only the shared files' blobs.
        let asked = try await want([blobB, "../../etc/passwd", String(repeating: "0", count: 64), blobA, 7],
                                   from: owner, identity: mac.identity, as: m1)
        check(asked.named == [blobA], "share_package names the shared blobs in `blobs`")
        check(asked.none == [blobB, "../../etc/passwd", String(repeating: "0", count: 64), ""],
              "a blob that is not shared (though the owner holds it), a bad id, an unknown id and a non-string are answered blob_none: \(asked.none.count)")
        check(asked.got.count == 1 && asked.got[blobA].map { fileBlobId(blob: $0) } == blobA,
              "the shared blob is sent, in pieces, and matches its id")
        check(owner.sharedBlob(blobA) != nil && owner.sharedBlob(blobB) == nil, "the host's test is sharedBlobs, not its blob store")

        // A kind's switch over a marked entry: `ids` is left alone.
        try await owner.setShareKind("file", true)
        let c4 = await owner.session.contents, s4 = ShareOps.state(c4)
        check(s4.kinds == ["file"] && !ShareOps.everything(s4) && s4.ids.contains(fileA.id)
              && ShareOps.blobs(c4) == fileBlobs,
              "Files on: every file is shared, the marked one stays marked")
        try await owner.setShareKind("file", false)
        check(ShareOps.blobs(await owner.session.contents) == [blobA], "Files off: the file chosen one by one is shared again")
        check(await settled(pair), "the kinds and marks sync to the owner's other device")
        let onPhone = ShareOps.state(await pair.guest.session.contents)
        check(onPhone.kinds.isEmpty && Set(items.map(\.id) + [fileA.id]).isSubset(of: Set(onPhone.ids)), "which shows the same")
    }

    static func mode(_ url: URL) -> UInt16 {
        var st = stat()
        return lstat(url.path, &st) == 0 ? UInt16(st.st_mode) & 0o777 : 0
    }

    static func run() async throws {
        print("-- sharing: marking, joining by QR, Get")
        let pair = try await unlock(host: mac, guest: phone)
        check(await settled(pair), "owner's Mac and phone unlocked")
        let owner = pair.host
        check(await owner.session.contents.shared == nil, "a vault that never shared has no sharing state")
        try await owner.save(EntryList.new(site: "share-a.example", username: "ann", password: "a-pw"))
        try await owner.save(EntryList.new(site: "share-b.example", username: "ben", password: "b-pw"))
        try await owner.save(EntryList.new(site: "share-c.example", username: "cat", password: "", notes: "no password"))
        let all0 = await owner.session.contents.entries
        let ea = all0.first { $0.host == "share-a.example" }!, eb = all0.first { $0.host == "share-b.example" }!
        let ec = all0.first { $0.host == "share-c.example" }!
        try await owner.setShared(ea.id, true)
        try await owner.setShared(ec.id, true)
        check(await settled(pair), "marking syncs to the owner's other device")
        let st0 = await pair.guest.session.contents.shared
        check(st0 != nil && st0!.createdAt > 0 && Set(st0!.ids) == [ea.id, ec.id] && !st0!.all && st0!.members.isEmpty,
              "the first change creates the state, on both devices")
        check(ShareOps.logins(await owner.session.contents).map(\.id) == [ea.id],
              "only the marked login with a password is shared (not one without a password)")

        // One of the vault's own devices is not a member of it.
        let own = try await scan(owner, identity: mac.identity, phone)
        check(shareError(own.host) == .ownVault && shareError(own.guest) == .denied && own.asked == nil
              && phone.store.member.membership() == nil,
              "the vault's own phone is refused, nothing asked: \"\(ShareError.ownVault.errorDescription!)\"")

        // The same phone after deleting the vault: asked about like a new phone.
        let kept = phone.store.main.vaultBytes()!
        try FileManager.default.removeItem(at: phone.store.main.vaultURL)
        let left = try await scan(owner, identity: mac.identity, phone, answer: false)
        try kept.write(to: phone.store.main.vaultURL)
        check(left.asked == phone.name && shareError(left.host) != .ownVault,
              "a phone of the vault that deleted it is asked about, not refused: \(left.asked ?? "-")")

        let m1 = Device("Member One")
        let no = try await scan(owner, identity: mac.identity, m1, answer: false)
        check(no.asked == "Member One", "a new phone: the owner is asked \"Share with \(no.asked ?? "-")?\"")
        check(shareError(no.guest) == .denied && shareError(no.host) == .denied
              && m1.store.member.membership() == nil && !m1.store.hasMain,
              "Don't: share_denied, \"\(ShareError.denied.errorDescription!)\", nothing stored")
        check(ShareOps.state(await owner.session.contents).members.isEmpty, "Don't adds no member")

        let yes = try await scan(owner, identity: mac.identity, m1)
        guard case .success(.shared(let from)) = yes.guest, case .success(let joined) = yes.host else {
            check(false, "Share: the phone joins (\(yes.guest), \(yes.host))"); return
        }
        check(from == "Test Mac" && joined.name == "Member One" && joined.joined,
              "Share: the phone shows \"Shared by \(from)\", the owner \"Shared with \(joined.name)\"")
        let sent = yes.sent
        check(sent.first.map { !$0.receiving && $0.name == "Member One" } == true
              && sent.last.map { $0.receiving && $0.total >= 1 && $0.done == $0.total } == true,
              "Share: the owner's picture waits on Member One, then fills its bar as the phone reports (share_progress): \(sent.map { "\($0.done)/\($0.total)" })")
        let st1 = ShareOps.state(await owner.session.contents)
        let m1Member = st1.members.first!
        let m1Ship = m1.store.member.membership()
        check(try st1.members.count == 1 && m1Member.kind == "phone" && m1Member.uid == 0 && m1Member.name == "Member One"
              && m1Member.identity == m1.pin && m1Member.key == (try m1.key.publicKey())
              && m1Member.id.count == 32, "the owner's state has the phone: id, name, kind, key, identity")
        check(try m1Ship?.member == m1Member.id && m1Ship?.from == "Test Mac" && m1Ship?.roster == mac.stored.roster
              && m1Ship?.mark == ShareOps.mark(try mac.stored.vault.toBytes()) && m1Ship?.owner == nil
              && m1.store.member.vaultBytes() == (try mac.stored.vault.toBytes()),
              "the member stores its membership and the owner's public vault beside the main vault's files")
        check(m1.slotFiles.isEmpty, "a member has no slot: nothing that can unlock")
        let digest1 = ShareOps.digest(await owner.session.contents)
        check(m1Member.lastSeen > 0 && m1Member.lastSeen <= VaultOps.now() && m1Member.synced == digest1
              && m1Member.sent.isEmpty && m1Member.sentSeq == 0,
              "after share_done the owner records lastSeen and synced = the current sharedDigest (\"Up to date\")")
        check(await settled(pair), "the tracking syncs")
        let guestM1 = ShareOps.state(await pair.guest.session.contents).members.first
        check(guestM1?.lastSeen == m1Member.lastSeen && guestM1?.synced == digest1,
              "the owner's other device shows the same status and time (from the vault)")
        check(try await found(m1, "share-a.example").map(\.password) == ["a-pw"], "the member's Get finds the shared login")
        let notB = try await found(m1, "share-b.example"), notC = try await found(m1, "share-c.example")
        let notBank = try await found(m1, "bank")
        check(notB.isEmpty && notC.isEmpty && notBank.isEmpty, "and nothing that is not shared")
        let fileLabels = await owner.session.contents.entries.compactMap { $0.file?.label }
        if let label = fileLabels.first {
            check(try await m1.quick.findWithFiles(site: label)?.isEmpty ?? true, "a file that is not shared is not found")
        }

        // Changes reach a phone member only on its next scan.
        try await owner.setShared(eb.id, true)
        check(try await found(m1, "share-b.example").isEmpty, "a newly shared login is not on the member before it scans")
        let waitContents = await owner.session.contents
        let waiting = ShareOps.state(waitContents).members.first!
        check(!waiting.synced.isEmpty && waiting.synced != ShareOps.digest(waitContents),
              "a change to what is shared: the member's synced differs (\"Update waiting\")")
        check(try await !owner.trackMember(waiting.id) { _ in }, "tracking that changes nothing saves nothing")
        let upd = try await scan(owner, identity: mac.identity, m1)
        guard case .success(.updated) = upd.guest, case .success(let again) = upd.host else {
            check(false, "a member's scan updates (\(upd.guest))"); return
        }
        check(upd.asked == nil && !again.joined && m1.store.member.membership()!.seq > m1Ship!.seq,
              "a member's scan: no question, \"Updated\", a newer package")
        check(try await found(m1, "share-b.example").map(\.username) == ["ben"], "the member now Gets it")

        // One member's own choice (Same as everyone else off): starts as the default, then its own.
        try await owner.setOwnChoice(m1Member.id, true)
        try await owner.setShared(eb.id, false, member: m1Member.id)
        let ownContents = await owner.session.contents
        check(ShareOps.state(ownContents).members.first?.own == true
              && ShareOps.logins(ownContents).contains { $0.id == eb.id }
              && !ShareOps.logins(ownContents, member: m1Member.id).contains { $0.id == eb.id }
              && ShareOps.digest(ownContents, member: m1Member.id) != ShareOps.digest(ownContents),
              "own: taken out of the member's own choice only: the default keeps it, the member has its own digest")
        let ownScan = try await scan(owner, identity: mac.identity, m1)
        guard case .success(.updated) = ownScan.guest else { check(false, "own: the member's scan updates (\(ownScan.guest))"); return }
        let ownB = try await found(m1, "share-b.example"), ownA = try await found(m1, "share-a.example")
        check(ownB.isEmpty && ownA.map(\.password) == ["a-pw"],
              "own: after its scan the member no longer Gets it, and still Gets the rest")
        let ownAfter = await owner.session.contents
        check(ShareOps.state(ownAfter).members.first?.synced == ShareOps.digest(ownAfter, member: m1Member.id),
              "own: up to date against its own choice")
        try await owner.setOwnChoice(m1Member.id, false)
        _ = try await scan(owner, identity: mac.identity, m1)
        check(try await found(m1, "share-b.example").map(\.username) == ["ben"], "own: Same as everyone else on again: it Gets it again")
        let updContents = await owner.session.contents
        let updated = ShareOps.state(updContents).members.first!
        check(updated.synced == ShareOps.digest(updContents) && updated.lastSeen >= waiting.lastSeen,
              "after the member's scan it is up to date again")
        try await owner.setShareKind("login", true)
        let upd2 = try await scan(owner, identity: mac.identity, m1)
        if case .success = upd2.guest {} else { check(false, "update after Logins on") }
        let allBank = try await found(m1, "bank"), allC = try await found(m1, "share-c.example")
        check(allBank.count >= 1 && allC.isEmpty, "Logins on: every login with a password reaches the member")
        try await owner.setShareKind("login", false)
        _ = try await scan(owner, identity: mac.identity, m1)
        let offBank = try await found(m1, "bank"), offA = try await found(m1, "share-a.example")
        check(offBank.isEmpty && offA.count == 1, "Logins off: only the marked logins again")
        try await kinds(pair, m1)
        check(ShareOps.logins(await owner.session.contents).allSatisfy { $0.totp == nil },
              "members never get one-time codes (a code needs two of the owner's devices)")

        // A member's saves.
        print("-- sharing: a member's saves")
        try await m1.quick.lockedAdd(EntryList.new(site: "member-new.example", username: "mo", password: "mo-pw"),
                                     main: m1.store.main)
        try await m1.quick.lockedAdd(EntryList.new(site: "share-a.example", username: "ann", password: "member-changed"),
                                     main: m1.store.main)
        // A save naming a login that is not shared with it (it can't see one, but a save can say anything).
        let before = await owner.session.contents
        let unshared = before.entries.first {
            !ShareOps.state(before).ids.contains($0.id) && !$0.password.isEmpty && $0.file == nil && $0.passkey == nil
                && Sites.lookupHost($0.host) != nil && !$0.id.hasPrefix("vulti-")
        }!
        var sneaky = EntryList.new(site: unshared.host, username: unshared.username, password: "sneaky")
        sneaky.editOf = unshared.username
        try await m1.quick.lockedAdd(sneaky, main: m1.store.main)
        check(m1.store.member.queuedSaves().count == 3, "the member's Adds wait in its inbox")
        let m1List = try await m1.quick.unsynced(main: m1.store.main)
        check(m1.store.unsyncedCount() == 3 && m1List.changes.count == 3 && m1List.changes.allSatisfy(\.shared)
              && m1List.changes.last?.site == "member-new.example" && m1List.changes.last?.what == "Added",
              "they are its unsynced changes, listed as saved for the owner")
        check(try await found(m1, "member-new.example").count == 1, "and Get finds them on the member at once")
        check(!(await owner.session.contents.entries.contains { $0.host == "member-new.example" }),
              "the owner has nothing before the member scans")
        let deliver = try await scan(owner, identity: mac.identity, m1)
        if case .success = deliver.guest {} else { check(false, "a delivering scan (\(deliver.guest))") }
        let after = await owner.session.contents
        let newOne = after.entries.first { $0.host == "member-new.example" }
        let stAfter = ShareOps.state(after)
        check(newOne != nil && newOne!.username == "mo" && stAfter.ids.contains(newOne!.id),
              "a member's new login becomes an entry and is shared at once")
        check(after.pending.contains { $0.host == "share-a.example" && $0.password == "member-changed" }
              && after.entries.first { $0.id == ea.id }?.password == "a-pw",
              "a change to an existing login is a pending save")
        check(!after.pending.contains { $0.password == "sneaky" }
              && after.entries.first { $0.id == unshared.id }?.password == unshared.password,
              "a save that would change a login that is not shared is dropped")
        check(m1.store.member.queuedSaves().isEmpty, "delivered saves leave the member's inbox")
        check(m1.store.unsyncedCount() == 0 && UnsyncedTest.files(m1.store.member, "note").isEmpty,
              "with their notes: nothing is unsynced")
        check(await settled(pair), "the owner's other device gets them too")
        check(try await found(m1, "member-new.example").count == 1, "the member still Gets its login, now from the package")

        // Packages: older ones are ignored, and they open only on their member.
        let ship = m1.store.member.membership()!
        let old = try sealSharePackage(memberKey: try m1.key.publicKey(), package: SharePackage(
            vault: try mac.stored.vault.toBytes(), roster: mac.stored.roster, from: "Old", member: ship.member,
            seq: ship.seq, logins: []))
        let opened = try openSharePackage(key: m1.key.provider(AuthGrant(context: nil)), ownKey: try m1.key.publicKey(), sealed: old)
        check(try MemberOps.check(opened, sealed: old, current: ship, ownKey: ship.key, owner: nil) == nil,
              "a package that is not newer than the stored one is ignored")
        var other = opened
        other.member = "0123456789abcdef0123456789abcdef"
        other.seq = ship.seq + 100
        check(try MemberOps.check(other, sealed: old, current: ship, ownKey: ship.key, owner: nil) == nil,
              "a package for another member id is ignored")
        let m2 = Device("Member Two")
        let forM1 = try await owner.session.sealShare(for: m1Member, from: "Test Mac").bytes
        let wrongOpen = (try? openSharePackage(key: m2.key.provider(AuthGrant(context: nil)), ownKey: try m2.key.publicKey(),
                                               sealed: forM1)) == nil
        check(wrongOpen, "a package sealed for one member does not open on another")

        // Pinning: a code from an owner device the member does not know
        // (added or replaced since its package) still works, but gets none
        // of its saves; the next scan from a device it knows delivers them.
        // (That such a device can neither remove nor move the member: the
        // Android engine test, same rule.)
        let shipBefore = m1.store.member.membership()!
        var stale = shipBefore
        let unknownPin = try ownIdentity(identity: SoftwareIdentity())
        for (id, k) in stale.roster where Pin.same(k, mac.pin) { stale.roster[id] = unknownPin }
        try m1.store.member.saveMembership(stale)
        try await m1.quick.lockedAdd(EntryList.new(site: "pinned.example", username: "p", password: "1"), main: m1.store.main)
        let fromUnknown = try await scan(owner, identity: mac.identity, m1)
        let restored = m1.store.member.membership()!
        if case .success = fromUnknown.guest {} else { check(false, "a scan from a device not in the roster (\(fromUnknown.guest))") }
        check(stale != shipBefore && restored.roster.values.contains { Pin.same($0, mac.pin) } && restored.seq > shipBefore.seq
              && m1.store.member.queuedSaves().count == 1 && fromUnknown.asked == nil,
              "a member whose roster lacks the owner's device takes its code, with no question, and gets the new roster; its save waits")
        _ = try await scan(owner, identity: mac.identity, m1)
        let delivered = await owner.session.contents.entries.contains { $0.host == "pinned.example" }
        check(m1.store.member.queuedSaves().isEmpty && delivered,
              "the next scan, from a device it knows, delivers it")
        // The same, for an owner device whose ML-DSA key differs from the roster's (same P-256 key).
        var olderPq = m1.store.member.membership()!
        for (id, k) in olderPq.roster where Pin.same(k, mac.pin) {
            var b = k; b[b.startIndex + 65 + 7] &+= 1; olderPq.roster[id] = b
        }
        try m1.store.member.saveMembership(olderPq)
        try await m1.quick.lockedAdd(EntryList.new(site: "pinned2.example", username: "p", password: "2"), main: m1.store.main)
        let fromNewPq = try await scan(owner, identity: mac.identity, m1)
        if case .success = fromNewPq.guest {} else { check(false, "a scan from a device with a new ML-DSA key (\(fromNewPq.guest))") }
        check(m1.store.member.membership()!.roster.values.contains(mac.pin) && m1.store.member.queuedSaves().count == 1,
              "a member whose roster has an older ML-DSA key for the owner's device takes its code and gets the new roster; its save waits")
        _ = try await scan(owner, identity: mac.identity, m1)
        let delivered2 = await owner.session.contents.entries.contains { $0.host == "pinned2.example" }
        check(m1.store.member.queuedSaves().isEmpty && delivered2, "and the next scan delivers it")
        // A phone posing as a member with someone else's member id.
        try FileManager.default.createDirectory(at: m2.store.member.dir, withIntermediateDirectories: true)
        try FileManager.default.copyItem(at: m1.store.member.membershipURL, to: m2.store.member.membershipURL)
        try FileManager.default.copyItem(at: m1.store.member.vaultURL, to: m2.store.member.vaultURL)
        let pose = try await scan(owner, identity: mac.identity, m2)
        check(shareError(pose.guest) == .removed && shareError(pose.host) == .removed && m2.store.member.membership() == nil,
              "another phone with a member's id gets share_removed")

        // Removed.
        try await owner.removeMember(m1Member.id)
        let pairSettled = await settled(pair)
        let guestState = ShareOps.state(await pair.guest.session.contents)
        check(pairSettled && guestState.members.isEmpty,
              "Remove syncs to the owner's other device")
        let gone = try await scan(owner, identity: mac.identity, m1)
        check(shareError(gone.guest) == .removed && shareError(gone.host) == .removed,
              "a removed phone gets share_removed: \"\(ShareError.removed.errorDescription!)\"")
        check(m1.store.member.membership() == nil && !m1.store.hasMain
              && !FileManager.default.fileExists(atPath: m1.store.member.quickURL.path)
              && !FileManager.default.fileExists(atPath: m1.store.member.inboxURL.path),
              "it leaves: membership, published vault, quick store and inbox are gone")
        check(m1.store.memberBlobs.all.isEmpty, "and the shared files it held")
        let back = try await scan(owner, identity: mac.identity, m1)
        if case .success(.shared) = back.guest {} else { check(false, "a phone that left can join again (\(back.guest))") }
        check(back.asked == "Member One", "a phone that left is asked about again, as a new phone")
        check(!m1.store.memberBlobs.all.isEmpty, "joining again brings the shared file's blob again")
        m1.store.member.leave(blobs: m1.store.memberBlobs)
        check(m1.store.member.membership() == nil && !m1.store.hasMain, "Leave removes the shared logins")
        check(m1.store.memberBlobs.all.isEmpty && !FileManager.default.fileExists(atPath: m1.store.member.keepBlobsURL.path),
              "and every shared file")

        // A member's device with a new quick key (Android moved it out of
        // StrongBox) scans again: still a member, sealed to its new key.
        let rk = Device("Member Rekey")
        _ = try await scan(owner, identity: mac.identity, rk)
        let newKey = SoftwareQuickKey()
        let rescan = try await scan(owner, identity: mac.identity, rk, quickKey: newKey)
        let rkMember = ShareOps.state(await owner.session.contents).members.first { $0.identity == rk.pin }
        var rekeyed = false
        if case .success = rescan.host { rekeyed = true }
        let newPub = try newKey.publicKey()
        check(rekeyed && rescan.asked == nil && rkMember?.key == newPub,
              "a member with a new device key is kept, nothing asked, and its new key recorded")
        if let id = rkMember?.id { try await owner.removeMember(id) }

        pair.lock()
        try mac.reload(); try phone.reload()

        let realState = try await macAccounts(unlocked: owner.session.unlocked)
        try mac.reload()
        try await decoy(realState: realState)
    }

    // MARK: Mac accounts

    /// Returns the real vault's sharing state at the end.
    /// Two linked owner devices, each with a shared folder of its own, as two
    /// Macs of one owner: the share loop of each (`keepShares`, run after
    /// every change) comes to rest, whether or not both versions of Vulti
    /// digest the same contents alike, and a change reaches both folders
    /// (the same steps as the desktop's `twoOwners`).
    static func twoOwners(_ what: String, digested: @escaping @Sendable (String) -> String) async throws {
        print("-- sharing: two owners, \(what)")
        let pair = try await unlock(host: mac, guest: phone)
        check(await settled(pair), "both unlocked")
        let names: @Sendable (UInt32) -> String? = { [7001: "Owner Account", 7002: "Member Account"][$0] }
        var counts: [Counted] = [], folders: [SharedFolder] = [], members: [SharedFolder] = []
        for i in 0..<2 {
            let root = tmp.appendingPathComponent("two-owners-\(UUID().uuidString)/Vulti", isDirectory: true)
            let owners = Counted()
            counts.append(owners)
            folders.append(SharedFolder(root: root, uid: 7001, owners: owners, accountName: names))
            members.append(SharedFolder(root: root, uid: 7002, owners: owners, accountName: names))
            let ctx = i == 0 ? ShareContext(folder: folders[0], from: "One") : ShareContext(folder: folders[1], from: "Two", digested: digested)
            await (i == 0 ? pair.host : pair.guest).session.setSharing(ctx)
        }
        let id = "two-owners-\(what)"
        /// Both folders had at least `least` packages and got nothing for two seconds.
        func rest(_ least: [Int]) async -> Bool {
            var last = counts.map(\.packages), since = Date()
            return await eventually(20) {
                let now = counts.map(\.packages)
                if now != last { last = now; since = Date() }
                return zip(now, least).allSatisfy { $0 >= $1 } && Date().timeIntervalSince(since) > 2
            }
        }
        for (i, h) in ["two-a.example", "two-b.example"].enumerated() {
            let e = EntryList.new(site: h, username: "u\(i)", password: "p\(i)")
            try await pair.host.save(e)
            if i == 0 { try await pair.host.setShared(e.id, true) }
        }
        // An account an earlier section shared with had its own packages of these logins: counted from here.
        check(await settled(pair), "both have what is shared")
        check(await rest([0, 0]), "\(what): nothing on its way")
        let base = counts.map(\.packages)
        let key = try SoftwareQuickKey().publicKey()
        func written() -> [Int] { zip(counts, base).map { $0.packages - $1 } }
        _ = try await pair.host.addMember(SharedMember(id: id, name: "Member Account", kind: "mac", key: key, identity: Data(), uid: 7002, addedAt: VaultOps.now()))
        check(await rest(base.map { $0 + 1 }), "\(what): a new member: each folder has its package, then nothing more is written (\(written()))")
        let first = written()
        check(first.allSatisfy { $0 <= 2 }, "\(what): one package a folder, or two when both start at once (\(first))")

        let mark = ShareOps.mark(try mac.stored.vault.toBytes())
        let was = folders.map { try? Data(contentsOf: $0.package(7002, mark)) }
        let b = await pair.host.session.contents.entries.first { $0.host == "two-b.example" && !$0.deleted }!
        try await pair.host.setShared(b.id, true)
        check(await rest(zip(base, first).map { $0 + $1 + 1 }), "\(what): a change is written to both folders, then nothing more (\(first), \(written()))")
        let changed = written()
        check(zip(folders, was).allSatisfy { f, old in (try? Data(contentsOf: f.package(7002, mark))) != old }
              && zip(changed, first).allSatisfy { $0 - $1 <= 2 }, "\(what): both packages are new, once")

        func status() async -> [ShareStatus] { await pair.host.session.contents.shareStatus }
        func own(_ s: [ShareStatus], _ device: UInt8) -> MemberStatus? { s.first { $0.device == device }?.members.first { $0.member == id } }
        let before = await status()
        for (i, d) in [pair.host.session.stored.deviceId, pair.guest.session.stored.deviceId].enumerated() {
            try members[i].writeSeen(mark: mark, seq: own(before, d)?.sentSeq ?? 0)
        }
        try await pair.host.cameToFront()
        try await pair.guest.cameToFront()
        var records = await status(), since = Date()
        let taken = await eventually {
            let m = ShareOps.state(await pair.host.session.contents).members.first { $0.id == id }
            return m.map { m in m.lastSeen > 0 && records.contains { own([$0], $0.device)?.sent == m.synced } } == true
        }
        let rested = await eventually(20) {
            let now = await status()
            if now != records { records = now; since = Date() }
            return Date().timeIntervalSince(since) > 2
        }
        check(taken && rested && written() == changed, "\(what): each owner sees its own package taken; no record or package follows (\(written()))")
        await pair.host.session.setSharing(nil)
        await pair.guest.session.setSharing(nil)
        try await pair.host.removeMember(id)
        for h in ["two-a.example", "two-b.example"] {
            if let e = await pair.host.session.contents.entries.first(where: { $0.host == h && !$0.deleted }) { try await pair.host.setShared(e.id, false) }
        }
        check(await settled(pair), "\(what): done")
        pair.lock()
    }

    /// `TestOwners` that counts the packages written.
    final class Counted: FileOwners, @unchecked Sendable {
        private let lock = NSLock()
        private var n = 0
        private let owners = TestOwners()
        var packages: Int { lock.withLock { n } }
        func owner(of url: URL, reported: UInt32) -> UInt32 { owners.owner(of: url, reported: reported) }
        func created(_ url: URL, by uid: UInt32) {
            if url.pathExtension == "bin" { lock.withLock { n += 1 } }
            owners.set(url, uid)
        }
    }

    static func macAccounts(unlocked: UnlockedVault) async throws -> SharedState? {
        print("-- sharing: Mac accounts through the shared folder")
        let root = tmp.appendingPathComponent("Users Shared/Vulti", isDirectory: true)
        let owners = TestOwners()
        let ownerUid: UInt32 = 7001, memberUid: UInt32 = 7002, strangerUid: UInt32 = 7003
        let names: @Sendable (UInt32) -> String? = { [7001: "Owner Account", 7002: "Member Account"][$0] }
        let ownerFolder = SharedFolder(root: root, uid: ownerUid, owners: owners, accountName: names)
        let memberFolder = SharedFolder(root: root, uid: memberUid, owners: owners, accountName: names)
        let acct = Device("Member Account")
        let mm = MacMember(folder: memberFolder, main: acct.store.main, blobs: acct.store.memberBlobs)
        let acctKey = try acct.key.publicKey()

        mm.publishCard(name: "Member Account", key: acctKey)
        check(ownerFolder.cards() == [SharedFolder.Card(uid: memberUid, name: "Member Account", key: acctKey)]
              && memberFolder.cards().isEmpty, "a card is published; the owner lists the other account, not itself")
        check(mode(root) == 0o777 && mode(ownerFolder.people) == 0o777 && mode(ownerFolder.card(memberUid)) == 0o644,
              "folders are 0777 and files 0644")
        // Cards that must not count.
        let fake = ownerFolder.card(strangerUid)
        try Wire.json(["v": 1, "uid": strangerUid, "name": "Fake", "key": Wire.b64(acctKey)]).write(to: fake)
        owners.set(fake, memberUid)
        check(!ownerFolder.cards().contains { $0.uid == strangerUid }, "a card not owned by its account is ignored")
        try FileManager.default.removeItem(at: fake)

        // The owner's Mac, unlocked, with the shared folder.
        let ctx = ShareContext(folder: ownerFolder, from: "Owner Account")
        let ostate = Box<UnlockedDevice.State>()
        let od = try await UnlockedDevice.start(stored: try mac.load("main")!, unlocked: unlocked, store: mac.store, outcome: nil,
                                                quick: nil, grant: nil, sharing: ctx, onState: { ostate.value = $0 })
        let mark = ShareOps.mark(try mac.stored.vault.toBytes())
        check(mm.offers().isEmpty, "nothing is offered before the owner shares")
        try await od.save(EntryList.new(site: "share-d.example", username: "dan", password: "d-pw"))
        let card = ownerFolder.cards().first!
        let member = try await od.addMember(ShareOps.newMember(name: card.name, kind: "mac", key: card.key,
                                                               identity: Data(), uid: card.uid))
        let pkgURL = ownerFolder.package(memberUid, mark)
        check(await eventually { FileManager.default.fileExists(atPath: pkgURL.path) },
              "Share with a Mac account: the package is written to shares/<uid>/<mark>.bin")
        func macState() async -> SharedMember? {
            ShareOps.state(await od.session.contents).members.first { $0.id == member.id }
        }
        let written = await macState()
        check(written?.sent == ShareOps.digest(await od.session.contents) && (written?.sentSeq ?? 0) > 0
              && written?.synced == "" && written?.lastSeen == 0,
              "writing the package records sent = sharedDigest and sentSeq (\"Nothing received yet\", \"Never connected\")")
        check(mode(ownerFolder.shares(memberUid)) == 0o777 && mode(pkgURL) == 0o644, "with the folder and file modes")
        // The shared file's blob, beside the package.
        let deedEntry = await od.session.contents.entries.first { $0.file?.label == "Sharedeed" }!
        let blobId = deedEntry.file!.blob
        let blobsDir = ownerFolder.blobsDir(memberUid, mark), blobURL = blobsDir.appendingPathComponent(blobId)
        check(blobsDir.lastPathComponent == "\(mark).blobs" && (try? Data(contentsOf: blobURL)) == mac.store.blobs.read(blobId)
              && mode(blobsDir) == 0o777 && mode(blobURL) == 0o644
              && (try? FileManager.default.contentsOfDirectory(atPath: blobsDir.path)) == [blobId],
              "the shared file's blob is written to shares/<uid>/<mark>.blobs/<blob id>, unchanged, and nothing else")
        let offers = mm.offers()
        check(offers == [SharedFolder.Offer(owner: ownerUid, ownerName: "Owner Account", mark: mark)],
              "the account is offered it, named by the system for the file's owner: \"\(offers.first?.ownerName ?? "-") shared logins with you\"")
        let ship = try await mm.use(offers[0], key: acct.key.provider(AuthGrant(context: nil)), ownKey: acctKey,
                                    quick: acct.quick, grant: AuthGrant(context: nil))
        check(ship.owner == ownerUid && ship.member == member.id && acct.store.member.membership() == ship && acct.store.member.vault() != nil
              && mm.offers().isEmpty, "Use: the package is accepted and the file's owner is pinned")
        let seenURL = memberFolder.seenFile(memberUid, mark)
        let seen = ownerFolder.seen(member: memberUid, mark: mark)
        check(seen?.seq == ship.seq && seen?.seq == written?.sentSeq && mode(seenURL) == 0o644,
              "accepting writes the account's .seen with the package's seq")
        // A .seen that is not the member's own is ignored.
        owners.set(seenURL, strangerUid)
        try await od.cameToFront()
        check(await macState()?.synced == "", "a .seen not owned by the member is ignored")
        owners.set(seenURL, memberUid)
        try await od.cameToFront()
        let took1 = await macState()
        check(took1?.synced == written?.sent && (took1?.lastSeen ?? 0) > 0 && (took1?.lastSeen ?? 0) <= VaultOps.now(),
              "the owner reads it (app to the front): synced = sent, lastSeen set (\"Up to date\")")
        let sharedBefore = await od.session.contents.shared
        try await od.cameToFront()
        check(await od.session.contents.shared == sharedBefore, "reading an unchanged .seen writes nothing")
        func get(_ site: String) async throws -> [FoundLogin] {
            let r = try await acct.quick.findWithFiles(site: site, refresh: { try mm.refresh(key: $0) }) ?? []
            await acct.quick.settled()
            return r
        }
        let gotA = try await get("share-a.example"), gotD = try await get("share-d.example")
        check(gotA.map(\.password) == ["a-pw"] && gotD.isEmpty, "the account's Get finds the shared login and nothing else")
        check(try mm.refresh(key: acct.key.provider(AuthGrant(context: nil))) == nil,
              "an unchanged package is not opened again")

        // A change: picked up at the next Get, before the lookup.
        let before = try Data(contentsOf: pkgURL)
        let ed = await od.session.contents.entries.first { $0.host == "share-d.example" }!
        try await od.setShared(ed.id, true)
        check(await eventually { (try? Data(contentsOf: pkgURL)) != before }, "a change is written as a new package")
        let resent = await macState()
        check(resent?.sent == ShareOps.digest(await od.session.contents) && resent?.sent != took1?.sent
              && resent?.synced == took1?.synced && (resent?.sentSeq ?? 0) > (written?.sentSeq ?? 0),
              "a change: a new sent and sentSeq; synced is the old digest until the account takes it (\"Update waiting\")")
        check(try await found(acct, "share-d.example").isEmpty, "the account does not have it before its next Get")
        check(try await get("share-d.example").map(\.username) == ["dan"], "the next Get opens the changed package first")
        check(acct.store.member.membership()!.seq > ship.seq, "and stores the newer seq")
        try await od.cameToFront()
        let took2 = await macState()
        check(ownerFolder.seen(member: memberUid, mark: mark)?.seq == resent?.sentSeq && took2?.synced == resent?.sent,
              "the Get that opened it wrote .seen; the owner then has the account up to date")

        // Packages that must not count.
        let saved = try Data(contentsOf: pkgURL)
        try saved.write(to: pkgURL)
        owners.set(pkgURL, strangerUid)
        check(memberFolder.package(mark: mark, owner: ownerUid) == nil, "a package not owned by the owner is ignored")
        let elsewhere = tmp.appendingPathComponent("elsewhere.bin")
        try saved.write(to: elsewhere)
        owners.set(elsewhere, ownerUid)
        try FileManager.default.removeItem(at: pkgURL)
        try FileManager.default.createSymbolicLink(at: pkgURL, withDestinationURL: elsewhere)
        check(memberFolder.package(mark: mark, owner: ownerUid) == nil && memberFolder.readAny(elsewhere) != nil,
              "a package that is a link is ignored")
        try FileManager.default.removeItem(at: pkgURL)
        try Data(count: SharedFolder.maxFile + 1).write(to: pkgURL)
        owners.set(pkgURL, ownerUid)
        check(memberFolder.package(mark: mark, owner: ownerUid) == nil, "a package over 1 MiB is ignored")
        try FileManager.default.removeItem(at: pkgURL)
        check(try await get("share-a.example").count == 1, "a missing package changes nothing")
        try saved.write(to: pkgURL)
        owners.set(pkgURL, ownerUid)

        // The shared file: read in place, never copied.
        let acctFiles = MemberFiles(member: acct.store.member, blobs: acct.store.memberBlobs, folder: memberFolder)
        let gotDeed = try await get("sharedeed")
        guard let deedRef = gotDeed.first?.fileRef else { check(false, "the account's Get finds the shared file"); return nil }
        check(gotDeed.count == 1 && gotDeed[0].shared && deedRef.blob == blobId, "the account's Get finds the shared file, with its reference")
        check(acctFiles.has(deedRef) && (try? acctFiles.open(deedRef)) == deed && acct.store.memberBlobs.all.isEmpty,
              "it opens to the same bytes, read in place: the account keeps no copy")
        check(deed.count > SharedFolder.maxFile && memberFolder.read(blobURL, from: ownerUid) == nil
              && memberFolder.blob(blobId, mark: mark, owner: ownerUid) != nil,
              "a blob file may be over 1 MiB (up to maxBlobSize); the 1 MiB rule holds for every other read")
        func notHere() -> Bool { (try? acctFiles.open(deedRef)) == nil }
        let goodBlob = try Data(contentsOf: blobURL)
        // Blob files that must not count.
        var wrong = goodBlob
        wrong[wrong.count - 1] ^= 1
        try wrong.write(to: blobURL)
        check(memberFolder.blob(blobId, mark: mark, owner: ownerUid) == nil && notHere(),
              "a blob file whose hash is not its name is ignored: \"\(FileError.notHere.errorDescription!)\"")
        try goodBlob.write(to: blobURL)
        owners.set(blobURL, strangerUid)
        check(memberFolder.blob(blobId, mark: mark, owner: ownerUid) == nil && !acctFiles.has(deedRef) && notHere(),
              "a blob file not owned by the owner is ignored")
        try FileManager.default.removeItem(at: blobURL)
        let elsewhereBlob = tmp.appendingPathComponent("elsewhere-blob")
        try goodBlob.write(to: elsewhereBlob)
        owners.set(elsewhereBlob, ownerUid)
        try FileManager.default.createSymbolicLink(at: blobURL, withDestinationURL: elsewhereBlob)
        owners.set(blobURL, ownerUid)
        check(memberFolder.blob(blobId, mark: mark, owner: ownerUid) == nil && !acctFiles.has(deedRef),
              "a blob file that is a link is ignored")
        try FileManager.default.removeItem(at: blobURL)
        try Data(count: SharedFolder.maxBlob + 1).write(to: blobURL)
        check(memberFolder.readAny(blobURL, max: SharedFolder.maxBlob) == nil && !acctFiles.has(deedRef),
              "a blob file over maxBlobSize is ignored")
        try FileManager.default.removeItem(at: blobURL)
        check(notHere(), "a missing blob file: not on this device yet")
        // The owner brings the folder in line again at its next change: the
        // blob it holds is written again, anything else there goes.
        let stray = blobsDir.appendingPathComponent("stray")
        try Data("x".utf8).write(to: stray)
        try await od.save(EntryList.new(site: "share-e.example", username: "eve", password: "e-pw"))
        check(await eventually { (try? Data(contentsOf: blobURL)) == goodBlob && !FileManager.default.fileExists(atPath: stray.path) },
              "the owner writes a missing blob again and deletes every other file in the folder")
        check((try? acctFiles.open(deedRef)) == deed, "and the account opens the file again")
        // No longer shared: the blob file goes before the next package.
        let pkgBeforeUnshare = try Data(contentsOf: pkgURL)
        try await od.setShared(deedEntry.id, false)
        check(await eventually { !FileManager.default.fileExists(atPath: blobURL.path) && (try? Data(contentsOf: pkgURL)) != pkgBeforeUnshare },
              "a file no longer shared: its blob file is deleted and a new package written")
        check(try await get("sharedeed").isEmpty, "and the account's next Get no longer finds it")
        try await od.setShared(deedEntry.id, true)
        check(await eventually { (try? Data(contentsOf: blobURL)) == goodBlob }, "shared again: the blob file is back")
        _ = try await get("sharedeed")

        // The account's Add goes to the shared inbox; the owner takes it in.
        try await acct.quick.lockedAdd(EntryList.new(site: "acct-new.example", username: "acc", password: "acc-pw"),
                                       main: acct.store.main)
        check(mm.deliver() == 1 && acct.store.member.queuedSaves().isEmpty, "every Add is written to inbox/<mark>/")
        let inboxDir = memberFolder.inbox(mark)
        let inboxFiles = try FileManager.default.contentsOfDirectory(at: inboxDir, includingPropertiesForKeys: nil)
        check(inboxFiles.count == 1 && inboxFiles[0].pathExtension == "bin" && mode(inboxFiles[0]) == 0o644
              && mode(inboxDir) == 0o777, "one save file, 0644, in a 0777 folder")
        // Saves the owner must not take.
        let foreign = inboxDir.appendingPathComponent("foreign.bin")
        try acct.store.member.vault()!.sealEntry(entry: EntryList.new(site: "foreign.example", username: "x", password: "x"))
            .write(to: foreign)
        owners.set(foreign, strangerUid)
        let big = inboxDir.appendingPathComponent("big.bin")
        try Data(count: ShareOps.maxSave + 1).write(to: big)
        owners.set(big, memberUid)
        let link = inboxDir.appendingPathComponent("link.bin")
        try FileManager.default.createSymbolicLink(at: link, withDestinationURL: inboxFiles[0])
        let took = try await od.session.takeInFolder()
        let oc = await od.session.contents
        let acctEntry = oc.entries.first { $0.host == "acct-new.example" }
        check(took == 1 && acctEntry != nil && ShareOps.state(oc).ids.contains(acctEntry!.id)
              && !oc.entries.contains { $0.host == "foreign.example" },
              "the owner takes in the member's save (an entry, shared) and nothing else")
        check(!FileManager.default.fileExists(atPath: inboxFiles[0].path)
              && FileManager.default.fileExists(atPath: foreign.path),
              "the taken save is deleted; a file not owned by a member, a link and one too large stay unused")

        // Remove: the package goes, `.removed` says so, the account leaves.
        let removedURL = ownerFolder.removedFile(memberUid, mark)
        try await od.removeMember(member.id)
        check(!FileManager.default.fileExists(atPath: pkgURL.path) && FileManager.default.fileExists(atPath: removedURL.path)
              && mode(removedURL) == 0o644, "Remove: the package is deleted and the empty .removed written")
        check(!FileManager.default.fileExists(atPath: blobsDir.path), "with its .blobs folder")
        // A `.removed` from someone else does not count.
        owners.set(removedURL, strangerUid)
        check(!mm.leaveIfRemoved() && acct.store.member.membership() != nil, "a .removed not owned by the owner is ignored")
        owners.set(removedURL, ownerUid)
        check(mm.leaveIfRemoved() && acct.store.member.membership() == nil && !acct.store.hasMain,
              "the account leaves (\"No longer shared\")")
        check(try await found(acct, "share-a.example").isEmpty, "and Gets nothing")
        // Shared again: the `.removed` goes.
        _ = try await od.addMember(ShareOps.newMember(name: card.name, kind: "mac", key: card.key, identity: Data(), uid: card.uid))
        check(await eventually { FileManager.default.fileExists(atPath: pkgURL.path)
                                 && !FileManager.default.fileExists(atPath: removedURL.path) },
              "sharing again writes the package and removes the .removed")
        // An account is never offered its own vault.
        let ownDev = Device("Own Vault Account")
        try ownDev.store.main.publish(mac.stored.vault)
        let ownVault = MacMember(folder: memberFolder, main: ownDev.store.main, blobs: ownDev.store.memberBlobs)
        check(ownVault.offers().isEmpty, "an account whose own vault is the one shared is offered nothing")
        let end = await od.session.contents.shared
        od.lock()
        return end
    }

    // MARK: decoy

    static func decoy(realState: SharedState?) async throws {
        print("-- sharing in the decoy vault")
        // A real member, with a save waiting, before the decoy is opened.
        let r0 = try await unlock(host: mac, guest: phone)
        _ = await settled(r0)
        check(await r0.host.session.contents.shared == realState, "the real vault's state is as the Mac left it")
        let m4 = Device("Real Member")
        let j4 = try await scan(r0.host, identity: mac.identity, m4)
        if case .success(.shared) = j4.guest {} else { check(false, "a real member joins (\(j4.guest))") }
        let realAfterJoin = await r0.host.session.contents.shared
        r0.lock()
        try mac.reload(); try phone.reload()
        try await m4.quick.lockedAdd(EntryList.new(site: "m4-new.example", username: "four", password: "m4-pw"),
                                     main: m4.store.main)
        let m4Ship = m4.store.member.membership()
        let m4Quick = try Data(contentsOf: m4.store.member.quickURL)

        let dq = try await unlock(host: mac, guest: phone, vault: "a wrong name")
        check(await settled(dq) && dq.host.session.stored.isDecoy, "the decoy vault is open on both")
        let host = dq.host
        check(await host.session.contents.shared == nil, "the decoy vault has its own sharing state, none yet")
        // The real member scans a host that is in its decoy vault.
        let wrong = try await scan(host, identity: mac.identity, m4, answer: false)
        check(shareError(wrong.guest) == .denied && shareError(wrong.host) == .denied && wrong.asked == m4.name,
              "a real member scanning a host in its decoy vault is asked about like a new phone; Don't is \"Not shared\"")
        let m4Kept = try Data(contentsOf: m4.store.member.quickURL)
        check(m4.store.member.membership() == m4Ship && m4Kept == m4Quick && m4.store.member.queuedSaves().count == 1,
              "and keeps its membership, quick store and inbox")
        let dqc = await host.session.contents
        check(dqc.shared == nil && !dqc.entries.contains { $0.host == "m4-new.example" },
              "the decoy host took nothing in and added no member")
        try await host.save(EntryList.new(site: "decoy-share.example", username: "dee", password: "d-pw"))
        let e = await host.session.contents.entries.first { $0.host == "decoy-share.example" }!
        try await host.setShared(e.id, true)
        // The other kinds too: a card by its kind's switch.
        try await host.save(Items.new(kind: "card", title: "Decoycard", fields: ["number": "5555 5555 5555 4444", "cvv": "321"], notes: ""))
        try await host.setShareKind("card", true)
        let dqSettled = await settled(dq)
        let dqGuest = ShareOps.state(await dq.guest.session.contents)
        check(dqSettled && dqGuest.ids == [e.id] && dqGuest.kinds == ["card"],
              "Share works in the decoy vault, on what it holds")
        let decoyRows = ShareOps.rows(await host.session.contents)
        check(decoyRows.map(\.kind.plural) == ["Logins", "Notes", "Cards", "IDs", "Wi-Fi", "Secret keys", "SSH keys", "Files"]
              && decoyRows.first { $0.id == "card" }?.count == "1 of 1 shared" && decoyRows.first { $0.id == "file" }?.count == "None yet",
              "the decoy's Sharing pane has the same rows; its Files row reads \"None yet\"")
        let m3 = Device("Decoy Member")
        let r = try await scan(host, identity: mac.identity, m3)
        if case .success(.shared) = r.guest {} else { check(false, "a phone joins the decoy's sharing (\(r.guest))") }
        check(try r.asked == "Decoy Member" && m3.store.member.membership()?.mark == ShareOps.mark(try host.session.stored.vault.toBytes())
              && m3.store.member.membership()?.mark != ShareOps.mark(try mac.stored.vault.toBytes()),
              "the same question and tick; the member holds the decoy vault")
        let m3d = try await found(m3, "decoy-share.example"), m3a = try await found(m3, "share-a.example")
        check(m3d.count == 1 && m3a.isEmpty, "it Gets what the decoy shares and nothing from the real vault")
        let m3card = try await get(m3, "decoycard"), m3real = try await get(m3, "sharevisa")
        check(m3card.count == 1 && m3card[0].shared && m3card[0].card?.number.filter(\.isNumber) == "5555555555554444"
              && m3card[0].totp == nil && m3real.isEmpty && m3.store.memberBlobs.all.isEmpty,
              "a card the decoy shares by kind reaches its member, without its CVV; nothing of the real vault's, and no file")

        // A phone with a vault of its own takes shared logins beside it.
        print("-- sharing beside a vault of the device's own")
        let both = Device("Own And Shared")
        try both.store.main.publish(mac.stored.vault)
        try await both.quick.lockedAdd(EntryList.new(site: "mine.example", username: "me", password: "mine-pw"),
                                       main: both.store.main)
        let bothScan = try await scan(host, identity: mac.identity, both)
        if case .success(.shared) = bothScan.guest {} else { check(false, "a phone with its own vault joins (\(bothScan.guest))") }
        check(try both.store.main.vaultBytes() == (mac.stored.vault.toBytes()) && both.store.member.membership() != nil
              && both.store.member.vaultBytes() == (try host.session.stored.vault.toBytes()),
              "its own vault stays the main vault; the shared one is in the member folder")
        let bothMine = try await found(both, "mine.example"), bothShared = try await found(both, "decoy-share.example")
        check(bothMine.count == 1 && bothShared.count == 1, "Get finds its own logins and the shared ones")
        let bothFill = try await both.quick.fill(site: "decoy-share.example")
        check(bothFill?.exact.count == 1, "AutoFill finds the shared ones too")
        try await both.quick.lockedAdd(EntryList.new(site: "mine2.example", username: "me", password: "m2"),
                                       main: both.store.main)
        check(try both.store.member.queuedSaves().isEmpty && both.store.main.unsyncedCount() == 2,
              "Add goes to its own vault, not to the owner")
        check(bothShared.allSatisfy(\.shared) && !bothMine.contains { $0.shared }, "Get marks the results that are shared")
        try await both.quick.lockedAdd(EntryList.new(site: "for-owner.example", username: "me", password: "fo"),
                                       main: both.store.main, toShared: true)
        var bothEdit = EntryList.new(site: bothShared[0].site, username: bothShared[0].username, password: "edited")
        bothEdit.editOf = bothShared[0].username
        try await both.quick.lockedAdd(bothEdit, main: both.store.main, toShared: true)
        check(try both.store.member.queuedSaves().count == 2 && both.store.main.unsyncedCount() == 2,
              "Save to shared, and an Edit of a shared login, go to the owner")
        let forOwner = try await found(both, "for-owner.example")
        check(forOwner.count == 1 && forOwner[0].shared, "Get finds the login saved to the shared ones, as shared")
        let sites = try MemberOps.sites(member: both.store.member, key: both.key.provider(AuthGrant(context: nil)))
        check(sites == ["decoy-share.example", "Decoycard"], "the unlocked vault lists what is shared, names only: \(sites ?? [])")
        both.store.member.leave(blobs: both.store.memberBlobs)
        await both.quick.eraseShared()
        let afterLeave = try await found(both, "decoy-share.example"), keptMine = try await found(both, "mine.example")
        check(afterLeave.isEmpty && keptMine.count == 1 && both.store.hasMain,
              "Leave removes the shared logins and keeps its own vault")

        // A member with no vault of its own: Add goes to the owner.
        let solo = Device("Member Only")
        _ = try await scan(host, identity: mac.identity, solo)
        try await solo.quick.lockedAdd(EntryList.new(site: "solo-add.example", username: "s", password: "s"),
                                       main: solo.store.main)
        check(!solo.store.hasMain && solo.store.member.queuedSaves().count == 1,
              "a member with no vault of its own adds for the owner")
        // A member of an earlier version kept its files in the main folder.
        let earlier = Device("Earlier Member")
        try FileManager.default.createDirectory(at: earlier.store.main.dir, withIntermediateDirectories: true)
        for (a, b) in [(solo.store.member.membershipURL, "membership.json"), (solo.store.member.vaultURL, "vault.bin"),
                       (solo.store.member.quickURL, "quick.bin")] {
            try FileManager.default.copyItem(at: a, to: earlier.store.main.dir.appendingPathComponent(b))
        }
        earlier.store.main.moveMembershipAside()
        let fm = FileManager.default
        check(!earlier.store.hasMain && earlier.store.member.membership() == solo.store.member.membership()
              && earlier.store.member.vault() != nil && fm.fileExists(atPath: earlier.store.member.quickURL.path)
              && !fm.fileExists(atPath: earlier.store.main.quickURL.path),
              "an earlier member's files move to the member folder")
        dq.lock()
        let real = try await unlock(host: mac, guest: phone)
        check(await settled(real), "the real vault opens again")
        let realAgain = await real.host.session.contents.shared
        check(realAgain == realAfterJoin,
              "the real vault's sharing state is untouched by the decoy's")
        // The decoy's member is a member of the other vault: asked about like
        // a new phone. Don't keeps what it has; Share moves it here.
        let refused = try await scan(real.host, identity: mac.identity, m3, answer: false)
        let decoyMark = m3.store.member.membership()?.mark
        check(shareError(refused.guest) == .denied && refused.asked == m3.name && m3.store.member.membership()?.mark == decoyMark,
              "the decoy's member scanning the real vault's QR is asked; Don't keeps its membership")
        let moved = try await scan(real.host, identity: mac.identity, m3)
        if case .success(.shared) = moved.guest {} else { check(false, "the decoy's member moves on Share (\(moved.guest))") }
        let realMark = ShareOps.mark(try real.host.session.stored.vault.toBytes())
        let realMembers = ShareOps.state(await real.host.session.contents).members
        check(m3.store.member.membership()?.mark == realMark && realMembers.contains { $0.name == m3.name },
              "on Share it moves to the real vault, which lists it")
        let m3Decoy = try await found(m3, "decoy-share.example"), m3Real = try await found(m3, "share-a.example")
        check(m3Decoy.isEmpty && !m3Real.isEmpty, "and Gets the real vault's shared logins, not the decoy's")
        // The real member updates normally from the real vault.
        let ok = try await scan(real.host, identity: mac.identity, m4)
        if case .success(.updated) = ok.guest {} else { check(false, "the real member updates (\(ok.guest))") }
        let m4Entry = await real.host.session.contents.entries.first { $0.host == "m4-new.example" }
        check(m4Entry != nil && m4.store.member.queuedSaves().isEmpty && m4.store.member.membership()!.seq > m4Ship!.seq,
              "then updates normally from the real vault, delivering its save")
        real.lock()
        try mac.reload(); try phone.reload()
    }
}
