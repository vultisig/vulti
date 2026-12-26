// Sharing with other people's phones, and automatic sync.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Owner [owner] hosts the share QR, [guest] scans it; [answer] is the owner's to "Share with <name>?" (null: not asked). */
fun shareWith(owner: Device, guest: Device, answer: Boolean? = true): Triple<Outcome, Outcome, String?> {
    owner.qrs.clear(); owner.asked.clear()
    val h = owner.hostShare()
    val qr = owner.qrs.next()
    val g = guest.shareScan(qr)
    var asked: String? = null
    if (answer != null) {
        asked = owner.asked.poll(10, TimeUnit.SECONDS)
        owner.engine.answerShare(answer)
    }
    return Triple(h.next(), g.next(), asked ?: owner.asked.poll())
}

/** Sharing (APP-PROTOCOL.md "Sharing"): owners' phones and the test Mac as host, phones and a doc-written phone as members. */
fun shareTest(net: LocalNet) {
    val hub = net.hub("Share Mac")
    val a = Device("Owner A", net)
    val b = Device("Owner B", net)
    check(setupVault(hub, a, b, "home") && unlockBoth(a, b, "home"), "share: an owner's vault on two phones, unlocked")
    val bank = a.vault!!.add("bank.com", "alice", "b4nk", "the notes go with it")
    val mail = a.vault!!.add("mail.example", "alice", "m41l", "")
    val wiki = a.vault!!.add("wiki.example", "", "", "a note, no password")
    val paper = a.vault!!.addFile("paper", "paper.txt", "text/plain", "never shared".toByteArray(), "")
    check(eventually { b.entry(paper.id) != null && b.entry(wiki.id) != null }, "share: four entries on both phones")
    check(a.vault!!.contents.shared == null && a.vault!!.sharedIds().isEmpty() && a.vault!!.sharedState().members.isEmpty(),
        "share: a vault that never shared has no state: nothing shared, no members")

    // ---- marking ----
    check(a.vault!!.setShared(a.entry(bank.id)!!, true) && a.vault!!.sharedIds() == setOf(bank.id) &&
        a.vault!!.contents.shared!!.createdAt > 0u, "share: Share marks a login; the state is created at the first change")
    check(eventually { b.vault!!.sharedIds() == setOf(bank.id) } && a.entries().none { it.id == "vulti-shared" },
        "share: the state syncs to the other phone, and is never an entry")
    check(throws<ProtocolException> { a.vault!!.setShared(a.entry(wiki.id)!!, true) } && a.vault!!.sharedIds() == setOf(bank.id) &&
        wiki.id !in shareableKinds(a.entries()) && shareableKinds(a.entries())[paper.id] == "file" && shareableKinds(a.entries())[bank.id] == "login",
        "share: a login without a password can never be shared (not in shareableKinds); a file and a login can")
    check(!a.vault!!.setShared(a.entry(bank.id)!!, true), "share: marking twice changes nothing")
    // A Mac account member, as the Mac would add it (written from the document); any public key stands in for its device key.
    val macMember = SharedMember(newEntryId(), "Guest account", "mac", WindowKey(1).publicKey, ByteArray(0), 502u, nowSeconds().toULong())
    val st0 = a.vault!!.contents.shared!!
    val forged = VaultLog().also { it.add(hub.unlocked.sealEntry(hub.vault, sharedEntry(st0.copy(members = st0.members + macMember, updatedAt = st0.updatedAt + 5u)))) }
    a.vault!!.applyDelta(forged.deltaFor(VaultLog().summary()))
    a.vault!!.add("carrier.example", "c", "1", "") // takes the record to the other phone
    check(a.vault!!.sharedState().members.map { it.id } == listOf(macMember.id) && eventually { b.vault!!.sharedState().members.size == 1 },
        "share: a Mac account member made on the Mac is in the state on both phones")

    // ---- a phone joins by QR after Share ----
    // The app's window (14 s): a scan's one approval must last while the owner takes in hundreds of saves.
    val m = Device("Pixel M", net, windowMs = 14_000)
    val slotsM = m.store.slotCount
    a.qrs.clear(); a.asked.clear()
    val hq = a.hostShare()
    val shareQr = a.qrs.next()
    check(throws<VultiException> { splitQr(shareQr) } && readScan(shareQr).let { it.purpose == SessionPurpose.SHARE && it.vaultName.isEmpty() && it.qr == shareQr },
        "share: the QR is exactly the offer, with no vault name; readOffer of the whole text gives purpose share")
    val gq = m.shareScan(shareQr)
    check(a.asked.next() == "Pixel M", "share: a new phone: the owner is asked \"Share with Pixel M?\"")
    a.engine.answerShare(true)
    val ho = hq.next(); val go = gq.next()
    check(ho is Outcome.SharedWith && ho.name == "Pixel M" && go is Outcome.SharedBy && go.from == "Owner A" && !go.updated,
        "share: after Share the owner shows Shared with Pixel M, the phone Shared by Owner A ($ho / $go)")
    check(m.approvals == 1 && m.finding == "device", "share: the phone asked once, right after the scan; opening and the quick store ran under it")
    val ms = m.vaults.membership()
    check(ms != null && m.vaults.isMember() && m.vaults.sharedVault()!!.contentEquals(hub.vault.toBytes()) && !m.vaults.hasVault() && ms.key.contentEquals(m.key.publicKey) &&
        ms.mark == vaultMark(hub.vault.toBytes()) && ms.from == "Owner A" && ms.roster.keys == setOf(1, 2, 3) &&
        ms.roster.getValue(2).contentEquals(ownIdentity(a.identity)) && ms.roster.getValue(1).contentEquals(ownIdentity(hub.identity)) &&
        m.store.slotCount == slotsM, "share: the membership is stored beside the main vault's files (published vault, roster, mark), never in a slot")
    val mj = Json.parseObject(String(m.store.membership!!))
    check(mj.keys == setOf("v", "member", "from", "seq", "key", "roster", "mark", "version") && mj["v"] == 1L && (mj["mark"] as String).length == 16 &&
        (mj["version"] as Long) > 0,
        "share: the membership file has the document's fields (no owner on a phone; the package's version)")
    val phoneMember = a.vault!!.sharedState().members.firstOrNull { it.kind == "phone" }
    check(phoneMember != null && phoneMember.name == "Pixel M" && phoneMember.identity.contentEquals(ownIdentity(m.identity)) &&
        phoneMember.key.contentEquals(m.key.publicKey) && phoneMember.uid == 0u && phoneMember.id == ms!!.member && phoneMember.id.length == 32 &&
        a.vault!!.sharedState().members.any { it.id == macMember.id }, "share: the new member is in the state: name, phone, its device key and identity; the Mac account stays")
    check(eventually { b.vault!!.sharedState().members.size == 2 }, "share: and on the other phone")
    check(phoneMember!!.lastSeen > 0u && phoneMember.synced == sharedDigest(a.vault!!.sharedState(), a.entries()) &&
        phoneMember.sent.isEmpty() && phoneMember.sentSeq == 0uL,
        "share: on share_done the host sets lastSeen and synced (the digest the package was built from)")
    check(eventually { b.vault!!.sharedState().members.firstOrNull { it.id == phoneMember.id }?.synced == phoneMember.synced },
        "share: and the tracking syncs to the other phone")

    // ---- what a member can Get ----
    m.biometrics()
    check(m.quick.find("bank").map { it.password to it.notes } == listOf("b4nk" to "the notes go with it"),
        "share: the member's Get finds the shared login, with its notes")
    m.biometrics()
    check(m.quick.lookup("mail.example").isEmpty(), "share: and not one that is not shared")
    m.biometrics()
    check(m.quick.find("paper").isEmpty() && run { m.biometrics(); m.quick.find("wiki").isEmpty() }, "share: not a file that is not shared, nor a login without a password")
    check(throws<NotApprovedException> { m.quick.lookup("bank.com") }, "share: each Get needs its own approval, as on any device")

    // ---- Share all, and an update only on the next scan ----
    check(a.vault!!.currentSharedDigest(phoneMember.id) == phoneMember.synced && eventually { b.vault!!.currentSharedDigest(phoneMember.id) == phoneMember.synced },
        "share: the digest the list compares with is the member's synced on both owner phones: Up to date")
    check(a.vault!!.setShareAll(true) && a.vault!!.sharedIds() == setOf(bank.id, mail.id, a.entries().first { it.host == "carrier.example" }.id),
        "share: the Logins switch shares every login with a password (no file, no note-only)")
    check(a.vault!!.currentSharedDigest(phoneMember.id) != phoneMember.synced, "share: once more is shared, that member has an update waiting")
    m.biometrics()
    check(m.quick.lookup("mail.example").isEmpty(), "share: the member has nothing new before it scans again")
    val (hu, gu, askedU) = shareWith(b, m, answer = null) // from the other owner phone: the member is known there too
    check(hu is Outcome.SharedWith && gu is Outcome.SharedBy && gu.updated && askedU == null && m.approvals == 7,
        "share: a phone that already shares gets its update with no question, from either owner phone ($hu / $gu)")
    m.biometrics()
    check(m.quick.lookup("mail.example").map { it.password } == listOf("m41l") && run { m.biometrics(); m.quick.find("bank").size == 1 },
        "share: after the scan the member gets every login")
    check(a.vault!!.setShareAll(false) && eventually { b.vault!!.sharedIds() == setOf(bank.id) }, "share: Share all off: back to what is marked")
    check(sharedLogins(a.vault!!.sharedState(), a.entries()).none { it.totp != null },
        "share: members never get one-time codes (a code needs two of the owner's devices)")

    // ---- a member's Add reaches the owner on the next scan ----
    m.biometrics()
    val shop = m.quick.saveLocked("shop.example", "mo", "sh0p")
    m.biometrics()
    m.quick.saveLocked("bank.com", "alice", "changed-by-member")
    m.biometrics()
    check(m.store.inboxCount == 2 && m.quick.lookup("shop.example").map { it.password } == listOf("sh0p"),
        "share: a member's Add is a locked save: in its inbox, and Get finds it there at once")
    m.biometrics()
    val memberUnsynced = m.quick.unsynced()
    check(m.vaults.unsyncedCount() == 2 && memberUnsynced.changes.map { "${it.site} ${it.what} ${it.shared}" } ==
        listOf("bank.com Added true", "shop.example Added true") && m.store.noteCount == 2,
        "unsynced: a member's saves are its unsynced changes, listed as saved for the owner")
    val (ha, ga, _) = shareWith(a, m, answer = null)
    check(m.vaults.unsyncedCount() == 0 && m.store.noteCount == 0, "unsynced: delivered saves take their notes with them")
    check(ha is Outcome.SharedWith && ga is Outcome.SharedBy && m.store.inboxCount == 0, "share: the next scan delivers the saves; the inbox is empty ($ha / $ga)")
    val shopEntry = a.entries().firstOrNull { it.host == "shop.example" }
    check(shopEntry != null && shopEntry.password == "sh0p" && shopEntry.id in a.vault!!.sharedIds(),
        "share: the new login became an entry and is shared at once")
    check(a.vault!!.contents.pending.any { it.host == "bank.com" && it.password == "changed-by-member" } && a.entry(bank.id)!!.password == "b4nk",
        "share: a change to an existing login is a pending save; the login is unchanged")
    m.biometrics()
    check(m.quick.lookup("shop.example").map { it.password } == listOf("sh0p") && run { m.biometrics(); m.quick.lookup("bank.com").map { it.password } == listOf("b4nk") },
        "share: the member's quick store is rebuilt from the package: its Add is there, its change is not")
    check(eventually { b.entry(shopEntry!!.id) != null && shopEntry.id in b.vault!!.sharedIds() }, "share: the other owner phone has the login, shared")

    // ---- a secure note shared one by one (SPEC.md 6.11): Get finds it, an Edit waits for review ----
    val note = a.vault!!.addItem("note", "Holiday house", emptyMap(), "Gate code 4512 (example)")
    check(a.vault!!.setShared(a.entry(note.id)!!, true) && note.id in a.vault!!.sharedIds(),
        "share: a secure note can be marked shared, one by one")
    val (hNote, gNote, _) = shareWith(a, m, answer = null)
    check(hNote is Outcome.SharedWith && gNote is Outcome.SharedBy && gNote.updated, "share: the note reaches the member with the next scan ($hNote / $gNote)")
    m.biometrics()
    val foundNote = m.quick.find("holiday").singleOrNull()
    check(foundNote != null && foundNote.item?.kind == "note" && foundNote.notes == "Gate code 4512 (example)" && foundNote.shared &&
        foundNote.id == note.id, "share: the member's Get finds the note by its title, with its text and its id")
    m.biometrics()
    m.quick.saveLockedNoteEdit(note.id, "Beach house", "Gate code 9000", listOf("title", "notes"))
    shareWith(a, m, answer = null)
    val notePending = a.vault!!.contents.pending.firstOrNull { it.item != null }
    check(notePending != null && notePending.matches == listOf(note.id) && notePending.item?.title == "Beach house" &&
        notePending.notes == "Gate code 9000" && a.entry(note.id)!!.notes == "Gate code 4512 (example)",
        "share: the member's Edit of the note is a pending save naming the note; the note is unchanged")
    a.vault!!.resolve(notePending!!, SaveResolution.Update(note.id))
    check(eventually { a.entry(note.id)?.let { it.item?.title == "Beach house" && it.notes == "Gate code 9000" } == true },
        "share: Update sets the note's title and text")
    check(a.vault!!.setShared(a.entry(note.id)!!, false) && note.id !in a.vault!!.sharedIds(), "share: Stop sharing the note")

    shareAnythingTest(net, a, b, m)

    // ---- a package sealed for one member does not open on another ----
    val other = Device("Pixel Q", net)
    val sealedForM = a.vault!!.sharePackage(phoneMember!!, "Owner A")
    other.key.authenticate(); m.key.authenticate()
    check(throws<VultiException> { openSharePackage(other.key, other.key.publicKey, sealedForM) } &&
        throws<VultiException> { openSharePackage(other.key, m.key.publicKey, sealedForM) } &&
        openSharePackage(m.key, m.key.publicKey, sealedForM).member == phoneMember.id,
        "share: a package sealed for one member does not open with another device's key")

    // ---- Don't, and a phone with its own vault ----
    val (hd, gd, askedD) = shareWith(a, other, answer = false)
    check(askedD == "Pixel Q" && hd == Outcome.Denied && gd == Outcome.NotShared && !other.vaults.isMember() && !other.vaults.hasVault(),
        "share: after Don't the phone is refused (share_denied: Not shared) and keeps nothing ($hd / $gd)")
    check(a.vault!!.sharedState().members.none { it.name == "Pixel Q" }, "share: and is not a member")
    a.qrs.clear()
    val hv = a.hostShare()
    val qrV = a.qrs.next()
    check(b.store.main != null && b.shareScan(qrV).next() == Outcome.NotShared && hv.next() == Outcome.Failed("own vault") &&
        !b.vaults.isMember(), "share: one of the vault's own phones is refused, nothing asked")
    a.qrs.clear()
    val hc = a.hostShare()
    a.qrs.next()
    a.engine.cancel()
    check(hc.next() == Outcome.Cancelled, "share: Cancel on the owner's QR stops it")

    // ---- pinning: a device the member does not know gets no saves, and cannot move or remove it ----
    m.biometrics()
    m.quick.saveLocked("pinned.example", "p", "1")
    val heldBefore = m.vaults.membership()!!
    val stranger = net.hub("Stranger Mac")
    val outRemoved = m.shareScan(stranger.shareOffer())
    val pR = stranger.opened.next()
    val helloR = stranger.expect(pR, "share_hello")
    pR.send(mapOf("t" to "share_removed"))
    check(outRemoved.next() == Outcome.Failed("unknown device") && (helloR["saves"] as List<*>).isEmpty() && helloR.str("member") == heldBefore.member &&
        m.vaults.isMember() && m.store.inboxCount == 1, "share: a member reaching a device it does not know sends no saves, and its \"removed\" is not taken")
    val outMove = m.shareScan(stranger.shareOffer())
    val pM = stranger.opened.next()
    val helloM = stranger.expect(pM, "share_hello")
    val otherVault = SharePackage(hub.decoyVault.toBytes(), mapOf(1.toUByte() to ownIdentity(stranger.identity), 2.toUByte() to hub.roster.getValue(2)),
        stranger.name, heldBefore.member, (nowSeconds() + 10).toULong(), emptyList(), 1u)
    pM.send(mapOf("t" to "share_package", "package" to B64.encode(sealSharePackage(helloM.bytes("key"), otherVault))))
    check(outMove.next() == Outcome.Failed("unknown device") && m.vaults.membership()!!.let { it.mark == heldBefore.mark && it.seq == heldBefore.seq } &&
        m.store.inboxCount == 1, "share: nor can it move the member to another vault")

    // ---- an owner device added or replaced since the member's package: its code still works ----
    m.store.membership = Membership(heldBefore.member, heldBefore.from, heldBefore.seq, heldBefore.key,
        heldBefore.roster + (2 to ownIdentity(stranger.identity)), heldBefore.mark, heldBefore.owner, heldBefore.version).toBytes()
    val (_, stale, _) = shareWith(a, m, answer = null)
    check(stale is Outcome.SharedBy && stale.updated && m.vaults.membership()!!.roster.getValue(2).contentEquals(ownIdentity(a.identity)) && m.store.inboxCount == 1,
        "share: a member whose roster lacks the owner's device takes its code, with no question, and gets the new roster; its save waits ($stale)")
    val (_, known, _) = shareWith(a, m, answer = null)
    check(known is Outcome.SharedBy && m.store.inboxCount == 0 && eventually { a.entries().any { it.host == "pinned.example" } },
        "share: the next scan, from a device it knows, delivers the save")

    // ---- an owner device whose ML-DSA key differs from the member's roster (same P-256 key): its code still works ----
    m.biometrics()
    m.quick.saveLocked("pinned2.example", "p", "2")
    val held2 = m.vaults.membership()!!
    val oldPq = ownIdentity(a.identity).copyOf().also { it[Pins.EC_LEN + 7] = (it[Pins.EC_LEN + 7] + 1).toByte() }
    val aId = held2.roster.entries.first { it.value.contentEquals(ownIdentity(a.identity)) }.key
    m.store.membership = Membership(held2.member, held2.from, held2.seq, held2.key, held2.roster + (aId to oldPq),
        held2.mark, held2.owner, held2.version).toBytes()
    val (_, pq, _) = shareWith(a, m, answer = null)
    check(pq is Outcome.SharedBy && pq.updated && m.vaults.membership()!!.roster.getValue(aId).contentEquals(ownIdentity(a.identity)) && m.store.inboxCount == 1,
        "share: a member whose roster has an older ML-DSA key for the owner's device takes its code and gets the new roster; its save waits ($pq)")
    val (_, pqKnown, _) = shareWith(a, m, answer = null)
    check(pqKnown is Outcome.SharedBy && m.store.inboxCount == 0 && eventually { a.entries().any { it.host == "pinned2.example" } },
        "share: and the next scan delivers it")

    // ---- the test Mac as host; an older package is ignored ----
    a.lock(); b.lock()
    var link = unlockWithHub(hub, a, "home")
    check(eventually { hub.sharedState()?.members?.size == 2 && hub.entries().any { it.id == shopEntry!!.id } }, "share: the Mac catches up with the state and the member's login")
    // A lock empties the vault while a member's session may be reading it: the members are then not known, never
    // none, since a member told it is one no more deletes what it was given.
    val open = a.vault!!
    check(eventually { open.membersNow()?.size == 2 }, "share: an open vault knows its members")
    val readings = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    val reader = Thread { while (true) readings.add(open.membersNow()?.size ?: break) }.also { it.start() }
    check(eventually { readings.isNotEmpty() }, "share: the members are read while the vault is open")
    a.lock()
    reader.join(5_000)
    check(!reader.isAlive && open.membersNow() == null && readings.all { it == 2 }, "share: a vault that locks never says it has no members (${readings.toSet()})")
    check(eventually { link.ended == "bye" || link.ended == "closed" }, "share: the phone locks; the Mac's link has stopped reading (${link.ended})")
    val heldQuick = m.store.sharedQuick
    val seqBefore = m.vaults.membership()!!.seq
    val versionBefore = m.vaults.membership()!!.version
    hub.changeShared { it.copy(ids = it.ids + mail.id) }
    val outOld = m.shareScan(hub.shareOffer())
    // The same version as the member's, and an older seq: not newer.
    val older = hub.serveShare(hub.opened.next(), seq = seqBefore - 100, version = versionBefore)
    val oOld = outOld.next()
    check(older == "shared" && oOld is Outcome.SharedBy && m.store.sharedQuick === heldQuick && m.vaults.membership()!!.seq == seqBefore,
        "share: a package not newer than the one the member has is ignored ($oOld)")
    m.biometrics()
    check(m.quick.lookup("mail.example").isEmpty(), "share: so the member still has the older logins")
    m.biometrics()
    m.quick.saveLocked("macsave.example", "z", "1")
    val outNew = m.shareScan(hub.shareOffer())
    val newer = hub.serveShare(hub.opened.next(), seq = seqBefore + 100)
    val oNew = outNew.next()
    check(newer == "shared" && oNew is Outcome.SharedBy && oNew.updated && oNew.from == hub.name && m.vaults.membership()!!.seq == seqBefore + 100,
        "share: a newer package from the Mac (written from the document) is taken ($oNew)")
    m.biometrics()
    check(m.quick.lookup("mail.example").map { it.password } == listOf("m41l") && hub.lastSaves.size == 1 &&
        hub.entries().any { it.host == "macsave.example" } && m.store.inboxCount == 0,
        "share: the member's save reached the Mac too, and the Mac's change reached the member")

    // ---- more than 256 saves; an oversize save ----
    val main = m.store.shared!!
    val mark = Vaults.inboxMark(main)
    repeat(300) { i -> m.store.addInbox(mark + memberSave(main, "bulk$i.example", "u", "p$i")) }
    m.store.addInbox(mark + ByteArray(70_000))
    val outBulk = m.shareScan(hub.shareOffer())
    hub.serveShare(hub.opened.next(), seq = seqBefore + 200)
    check(outBulk.next() is Outcome.SharedBy && hub.lastSaves.size == 256 && hub.lastSaves.all { it.size <= 65_536 } && m.store.inboxCount == 44,
        "share: a member sends at most 256 saves at a time and never an oversize one; the rest wait (${hub.lastSaves.size} sent, ${m.store.inboxCount} left)")
    val outRest = m.shareScan(hub.shareOffer())
    hub.serveShare(hub.opened.next(), seq = seqBefore + 300)
    check(outRest.next() is Outcome.SharedBy && hub.lastSaves.size == 44 && m.store.inboxCount == 0 &&
        hub.entries().count { it.host.startsWith("bulk") } == 300, "share: the next scan delivers the rest")

    // A phone owner takes in only the first 256 of a member's saves, each at most 65536 bytes (a doc-written member).
    link = unlockWithHub(hub, a, "home")
    check(eventually { a.entries().count { it.host.startsWith("bulk") } == 300 }, "share: the owner phone has the Mac's logins")
    check(eventually { a.link?.linked == true }, "share: the owner phone is linked to the Mac (phone: ${a.link?.endReason}, Mac: ${link.ended})")
    a.link!!.bye() // stays unlocked, not linked
    // "closed" too: the Mac's pings can still be unread when the phone closes, and a reset may beat the bye.
    check(eventually { link.ended == "bye" || link.ended == "closed" } && a.vault != null && a.link?.linked != true,
        "share: the phone leaves the link and stays unlocked (${link.ended})")
    val doc = DocMember("Doc Phone")
    a.qrs.clear(); a.asked.clear()
    var hDoc = a.hostShare()
    var qrDoc = a.qrs.next()
    val first = thread { a.asked.next(); a.engine.answerShare(true) }
    check(doc.scan(net.advertised.getValue("Owner A"), qrDoc) == "share_package" && doc.member.isNotEmpty() &&
        doc.logins.map { it.id }.toSet() == a.vault!!.sharedIds() && doc.logins.all { l -> l.file == null && l.notes == a.entries().single { it.id == l.id }.notes } &&
        hDoc.next() is Outcome.SharedWith, "share: a phone host answers a member phone written from the document; logins carry their notes")
    first.join()
    val docSaves = listOf(ByteArray(70_000) { 1 }) + (0 until 299).map { memberSave(doc.vault!!, "doc$it.example", "d", "p$it") }
    a.qrs.clear(); a.asked.clear()
    hDoc = a.hostShare()
    qrDoc = a.qrs.next()
    val docSeq = doc.seq
    check(doc.scan(net.advertised.getValue("Owner A"), qrDoc, docSaves) == "share_package" && hDoc.next() is Outcome.SharedWith && a.asked.isEmpty(),
        "share: a known member is answered with no question")
    val docEntries = a.entries().filter { it.host.startsWith("doc") }.map { it.host }.toSet()
    check(docEntries == (0 until 255).map { "doc$it.example" }.toSet() && doc.seq > docSeq &&
        (0 until 255).all { i -> a.entries().first { it.host == "doc$i.example" }.id in a.vault!!.sharedIds() },
        "share: of more than 256 saves only the first 256 are taken; the oversize one is skipped (${docEntries.size} entries)")
    check(doc.logins.any { it.host == "doc0.example" } && doc.logins.none { it.host == "doc255.example" },
        "share: the package is made after the take-in, so the member's new logins are in it")

    // ---- removed ----
    check(a.vault!!.removeMember(phoneMember.id) && a.vault!!.sharedState().members.none { it.id == phoneMember.id }, "share: Remove takes the phone out of the state")
    val (hr, gr, _) = shareWith(a, m, answer = null)
    check(hr == Outcome.Failed("not a member") && gr == Outcome.NoLongerShared, "share: a removed phone gets share_removed ($hr / $gr)")
    check(!m.vaults.isMember() && m.store.shared == null && m.store.sharedQuick == null && m.store.pkg == null &&
        m.store.inboxCount == 0 && m.store.membership == null,
        "share: and leaves: no membership, published vault, quick store or inbox")
    check(m.store.memberBlobs.isEmpty(), "share: nor a shared file's blob")
    m.biometrics()
    check(m.quick.lookup("bank.com").isEmpty(), "share: Get finds nothing after leaving")
    check(a.vault!!.sharedState().members.any { it.id == macMember.id && it.kind == "mac" && it.uid == 502u && it.key.contentEquals(macMember.key) && it.identity.isEmpty() },
        "share: the Mac account member survived every edit made on the phone (marks, share all, add, take-in, remove)")
    a.lock()

    // ---- the decoy vault shares on its own state ----
    check(unlockBoth(a, b, "home") && eventually { a.vault!!.ready && b.vault!!.ready }, "share: the real vault again")
    a.vault!!.setInDecoy(a.entry(mail.id)!!, true)
    val realState = a.vault!!.sharedState()
    a.lock(); b.lock()
    check(unlockBoth(a, b, "not home") && a.vault!!.isDecoy && eventually { a.vault!!.ready && a.entries().map { it.id } == listOf(mail.id) },
        "share: the decoy vault, showing the one login chosen for it")
    check(a.vault!!.contents.shared == null && a.vault!!.sharedIds().isEmpty(), "share: the decoy has no sharing of the real vault's")
    check(a.vault!!.setShared(a.entry(mail.id)!!, true) && eventually { b.vault!!.sharedIds() == setOf(mail.id) }, "share: Share works inside the decoy, on its own state")
    val n = Device("Pixel N", net)
    val (hn, gn, askedN) = shareWith(a, n)
    val decoyOf2 = a.vault!!.vaultBytes
    check(askedN == "Pixel N" && hn is Outcome.SharedWith && gn is Outcome.SharedBy && n.vaults.sharedVault()!!.contentEquals(decoyOf2), "share: a phone joins the decoy's sharing ($hn / $gn)")
    n.biometrics()
    check(n.quick.lookup("mail.example").map { it.password } == listOf("m41l") && run { n.biometrics(); n.quick.lookup("bank.com").isEmpty() },
        "share: and gets what the decoy shares")
    check(a.vault!!.sharedState().members.map { it.name } == listOf("Pixel N"), "share: the decoy's members are its own")
    // The decoy shares anything too, with the same switches, on what it holds; it holds no file.
    val decoyRows = Sharing.view(a.vault!!.contents.shared, a.entries()).rows
    check(decoyRows.map { it.plural } == listOf("Logins", "Notes", "Cards", "IDs", "Wi-Fi", "Secret keys", "SSH keys", "Files") &&
        decoyRows.first { it.kind == "login" }.line == "1 of 1 shared" && decoyRows.first { it.kind == "file" }.line == "None yet",
        "any: the decoy's Sharing pane has the same rows; its Files row reads None yet (${decoyRows.map { it.line }})")
    check(a.vault!!.setShareEverything(true) && Sharing.everything(a.vault!!.sharedState()) && a.vault!!.sealShare(a.vault!!.sharedState().members[0], "x").blobs.isEmpty(),
        "any: Everything works inside the decoy, on its own state; no blob is shared")
    check(a.vault!!.setShareEverything(false) && a.vault!!.sharedIds() == setOf(mail.id), "any: and off again: back to what the decoy marked")
    // ---- a decoy's member asks for a login: the marks on its session are the decoy's, and its answers reach it ----
    val dbot = Device("Decoy Bot", net, windowMs = 14_000)
    dbot.auto.openGrant = { sealed -> dbot.key.authenticate(); openLoginGrant(dbot.key, dbot.key.publicKey, sealed) }
    a.qrs.clear(); a.asked.clear()
    val hdq = a.hostShare()
    val qd = a.qrs.next()
    val gdq = dbot.async { it.joinShare(readScan(qd).qr, "", agent = true) }
    a.asked.poll(10, TimeUnit.SECONDS); a.engine.answerShare(true)
    val (hdo, gdo) = hdq.next() to gdq.next()
    check(hdo is Outcome.SharedWith && gdo is Outcome.SharedBy && dbot.vaults.membership()!!.mark == vaultMark(decoyOf2), "marks: a bot joins the decoy's sharing, under the decoy's mark ($hdo / $gdo)")
    a.auto.start(); dbot.auto.start()
    fun asks(reason: String): String {
        val id = dbot.auto.askLogins(listOf(mail.id), "use", reason, "Decoy Bot")!!
        check(eventually { a.auto.loginAsks().any { it.id == id } }, "marks: the decoy's member's ask, with the decoy's mark, is taken by the decoy's session ($reason)")
        return id
    }
    val d1 = asks("one")
    check(a.auto.allowLogins(d1, listOf(mail.id), 15) != null && eventually { dbot.auto.myLoginAsk(d1)?.state == MyLoginAsk.State.ALLOWED },
        "marks: a decoy's member gets its grant: the mark sent on a decoy session is the decoy's")
    val d2 = asks("two")
    check(a.auto.declineLoginAsk(d2) && eventually { dbot.auto.myLoginAsk(d2)?.state == MyLoginAsk.State.DECLINED }, "marks: and hears a decline")
    // With no mark (a device from before homes): taken.
    val d3 = asks("three")
    a.auto.home(0)!!.marks = false
    check(a.auto.declineLoginAsk(d3) && eventually { dbot.auto.myLoginAsk(d3)?.state == MyLoginAsk.State.DECLINED }, "marks: an answer with no mark passes")
    a.auto.home(0)!!.marks = true
    // With another vault's mark: dropped by the member's session, which is of the decoy only.
    val d4 = asks("four")
    a.auto.home(0)!!.markAs = vaultMark(a.vaults.homeVault()!!)
    check(a.auto.declineLoginAsk(d4) && run { Thread.sleep(3_000); dbot.auto.myLoginAsk(d4)?.state != MyLoginAsk.State.DECLINED },
        "marks: an answer that names another vault than the session's is dropped (${dbot.auto.myLoginAsk(d4)?.state})")
    a.auto.home(0)!!.markAs = null
    // The decoy open here, the vault's other device locked: its camera ask and its code piece are still delivered
    // (what it sends carries the home's real vault's mark, and an own-device session takes that).
    val otpD = a.vault!!.add("otp-d.example", "d", "0tp-d", "", totp = totpFromSecret("JBSWY3DPEHPK3PXP", "OtpD", "d"))
    check(eventually { b.entry(otpD.id)?.totp != null }, "marks: a login with a code, in the decoy")
    b.auto.start()
    val scanU = b.auto.scanAsk("export", b.name)
    check(eventually { a.scanAsks.any { it.first == scanU } }, "marks: with the decoy open on both, a camera ask is delivered")
    b.auto.scanAskEnd(scanU)
    b.lock()
    val scanD = b.auto.scanAsk("unlock", b.name)
    check(eventually { a.scanAsks.any { it.first == scanD } }, "marks: with the decoy open, a locked device's camera ask is delivered")
    b.auto.scanAskEnd(scanD)
    a.vault!!.delete(a.entry(otpD.id)!!)
    // A decline made after the decoy locked: what the member hears later carries its own session's mark, never the home's.
    val d5 = asks("five")
    a.lock()
    val late = a.auto.declineLoginAsk(d5)
    check(unlockBoth(a, b, "not home") && a.vault!!.isDecoy && eventually { a.vault!!.ready }, "marks: the decoy again")
    check(late && eventually { dbot.auto.myLoginAsk(d5)?.state == MyLoginAsk.State.DECLINED },
        "marks: a decline made after the decoy locked reaches its member under the decoy's mark (${dbot.auto.myLoginAsk(d5)?.state})")
    b.auto.stop()
    a.auto.stop(); dbot.auto.stop()
    a.vault!!.sharedState().members.firstOrNull { it.name == "Decoy Bot" }?.let { a.vault!!.removeMember(it.id) }
    a.lock(); b.lock()
    check(unlockBoth(a, b, "home") && eventually { a.vault!!.ready } && !a.vault!!.isDecoy, "share: the real vault once more")
    val after = a.vault!!.sharedState()
    check(after.ids == realState.ids && after.all == realState.all && after.members.map { it.id } == realState.members.map { it.id } &&
        after.updatedAt == realState.updatedAt, "share: the decoy's sharing never touched the real vault's")

    // ---- the owner answers after the approval window; a lapsed approval is asked again ----
    val w = Device("Pixel W", net, windowMs = 2_000)
    w.staleApprovals = 1
    a.qrs.clear(); a.asked.clear()
    val hw = a.hostShare()
    val gw = w.shareScan(a.qrs.next())
    val askedW = a.asked.poll(10, TimeUnit.SECONDS)
    Thread.sleep(3_000) // longer than the guest key's 2 s window
    a.engine.answerShare(true)
    val hwo = hw.next(); val gwo = gw.next()
    check(askedW == "Pixel W" && hwo is Outcome.SharedWith && gwo is Outcome.SharedBy && w.vaults.isMember() && w.shareAsks == 2,
        "share: the owner answering after the guest's approval window still shares; a lapsed approval is asked again ($hwo / $gwo, asked ${w.shareAsks})")
    val wHost = a.vault!!.sharedIds().mapNotNull { a.entry(it) }.first { it.password.isNotEmpty() }
    w.biometrics()
    check(w.quick.lookup(wHost.host).any { it.password == wHost.password }, "share: and its quick store was built (${wHost.host})")

    // ---- the picture's steps; a slow key outlasts its window: each approval carries on ----
    val slow = Device("Pixel S", net, windowMs = 1_500)
    slow.key.slowMs = 8 // the window runs out a few times over the shared sites
    net.hiddenUntil = System.currentTimeMillis() + 3_000 // the owner's device is not seen at first
    a.qrs.clear(); a.asked.clear(); a.sendSteps.clear()
    val hs = a.hostShare()
    val gs = slow.shareScan(a.qrs.next())
    val askedS = a.asked.poll(20, TimeUnit.SECONDS)
    a.engine.answerShare(true)
    val hso = hs.next(); val gso = gs.next()
    val sites = slow.shareSteps.last().total
    check(askedS == "Pixel S" && hso is Outcome.SharedWith && gso is Outcome.SharedBy && slow.vaults.isMember(),
        "share: a phone that scans before the owner's device is seen keeps looking and joins ($hso / $gso)")
    val steps = slow.shareSteps.map { it.step }.distinct()
    check(steps == listOf(ShareProgress.Step.FINDING, ShareProgress.Step.WAITING, ShareProgress.Step.RECEIVING) &&
        slow.shareSteps.first { it.step == ShareProgress.Step.WAITING }.owner == "Owner A",
        "share: the picture goes finding, then waiting on Owner A, then receiving ($steps)")
    val received = slow.shareSteps.filter { it.step == ShareProgress.Step.RECEIVING }.map { it.done }
    check(sites >= 3 && received.zipWithNext().all { (x, y) -> y >= x } && received.last() == sites,
        "share: receiving counts up to every site (${received.size} steps to ${received.last()} of $sites)")
    // The owner's device draws the same bar: waiting on Pixel S, then counting up as it reports (share_progress).
    val sent = a.sendSteps.toList()
    val sentDone = sent.filter { it.step == ShareProgress.Step.RECEIVING }.map { it.done }
    check(sent.firstOrNull()?.step == ShareProgress.Step.WAITING && sent.all { it.owner == "Pixel S" } &&
        sentDone.isNotEmpty() && sentDone.zipWithNext().all { (x, y) -> y >= x } && sentDone.last() == sites &&
        sent.last().total == sites && sentDone.size <= received.size,
        "share: the owner's picture waits on Pixel S, then counts up to every site ($sentDone of $sites)")
    check(slow.shareAsks in 2..sites, "share: a key slower than its window asks again, and each approval carries on (${slow.shareAsks} asks, $sites sites)")
    val sHost = a.vault!!.sharedIds().mapNotNull { a.entry(it) }.first { it.password.isNotEmpty() }
    slow.key.slowMs = 0
    slow.biometrics()
    check(slow.quick.lookup(sHost.host).any { it.password == sHost.password }, "share: and every site is in its quick store")

    // ---- a real member, for the vault-mark checks below ----
    val r = Device("Pixel R", net)
    val (hR0, gR0, askedR) = shareWith(a, r)
    check(askedR == "Pixel R" && hR0 is Outcome.SharedWith && gR0 is Outcome.SharedBy && r.vaults.sharedVault()!!.contentEquals(a.vault!!.vaultBytes) &&
        r.vaults.membership()!!.mark == docMark(a.vault!!.vaultBytes), "share: a phone joins the real vault's sharing; its membership holds the vault mark ($hR0 / $gR0)")
    a.lock(); b.lock()
    check(unlockBoth(a, b, "still not home") && eventually { a.vault!!.ready && a.vault!!.sharedState().members.map { it.name } == listOf("Pixel N") },
        "share: after a real unlock the decoy keeps its own sharing")

    // ---- the vault mark: an owner in its decoy vault never removes a real member ----
    val rMember = r.vaults.membership()!!
    val rMain = r.store.shared!!
    r.store.addInbox(Vaults.inboxMark(rMain) + memberSave(rMain, "rsave.example", "r", "pr"))
    val rQuick = r.store.sharedQuick!!.copyOf()
    val rAsks = r.shareAsks
    val (hx, gx, askedX) = shareWith(a, r, answer = false)
    check(hx == Outcome.Denied && gx == Outcome.NotShared && askedX == r.name && r.shareAsks == rAsks,
        "share: a real member scanning the owner in its decoy vault is asked about like a new phone; Don't is Not shared ($hx / $gx)")
    check(r.vaults.membership()!!.let { it.member == rMember.member && it.seq == rMember.seq && it.mark == rMember.mark } &&
        r.store.shared!!.contentEquals(rMain) && r.store.sharedQuick!!.contentEquals(rQuick) && r.store.inboxCount == 1 &&
        a.vault!!.sharedState().members.map { it.name } == listOf("Pixel N") && a.entries().none { it.host == "rsave.example" },
        "share: it keeps its membership, quick store and inbox; the decoy took nothing in")
    a.lock(); b.lock()
    check(unlockBoth(a, b, "home") && eventually { a.vault!!.ready } && !a.vault!!.isDecoy, "share: the real vault again, for the update")
    val (hU2, gU2, askedU2) = shareWith(a, r, answer = null)
    check(hU2 is Outcome.SharedWith && gU2 is Outcome.SharedBy && gU2.updated && askedU2 == null && r.store.inboxCount == 0 &&
        r.vaults.membership()!!.seq > rMember.seq && eventually { a.entries().any { it.host == "rsave.example" } },
        "share: the same member then updates normally from the real vault; its save is taken in ($hU2 / $gU2)")
    val (hn2, gn2, askedN2) = shareWith(a, n, answer = true)
    check(hn2 is Outcome.SharedWith && gn2 is Outcome.SharedBy && !gn2.updated && askedN2 == n.name && n.vaults.isMember() &&
        n.vaults.sharedVault()!!.contentEquals(a.vault!!.vaultBytes) && n.vaults.membership()!!.mark == vaultMark(a.vault!!.vaultBytes),
        "share: a member of the decoy's sharing scanning the real vault is asked, and on Share moves to it ($hn2 / $gn2)")
    check(a.vault!!.sharedState().members.any { it.name == n.name }, "share: the real vault now lists the moved phone")

    // ---- shared logins beside a vault of the phone's own ----
    val o = Device("Pixel O", net)
    o.store.main = decoyOf2 // a vault of its own, not the one shared
    o.biometrics()
    o.quick.saveLocked("mine.example", "me", "mine-pw")
    val (ho2, go2, askedO) = shareWith(a, o, answer = true)
    check(askedO == "Pixel O" && ho2 is Outcome.SharedWith && go2 is Outcome.SharedBy && o.vaults.isMember() &&
        o.vaults.homeVault()!!.contentEquals(decoyOf2) && o.vaults.sharedVault()!!.contentEquals(a.vault!!.vaultBytes),
        "share: a phone with a vault of its own joins; its own stays the main vault ($ho2 / $go2)")
    val sharedHost = a.entries().first { it.id in a.vault!!.sharedIds() && it.password.isNotEmpty() }.host
    o.biometrics()
    val oShared = o.quick.lookup(sharedHost)
    o.biometrics()
    val oMine = o.quick.lookup("mine.example")
    check(oShared.isNotEmpty() && oMine.map { it.password } == listOf("mine-pw"), "share: Get finds its own logins and the shared ones")
    val inboxBefore = o.store.inboxCount
    o.biometrics()
    o.quick.saveLocked("mine2.example", "me", "m2")
    check(o.store.inboxCount == inboxBefore + 1 && o.vaults.sharedSaves().isEmpty(), "share: Add goes to its own vault, not to the owner")
    // Get says which results are shared; Add can choose the shared logins; an Edit of a shared login goes to the owner.
    o.biometrics()
    val oFound = o.quick.find(sharedHost)
    o.biometrics()
    check(oFound.isNotEmpty() && oFound.all { it.shared } && o.quick.find("mine.example").none { it.shared },
        "share: Get marks the results that are shared")
    val sharedLogin = a.entries().first { it.host == sharedHost && it.id in a.vault!!.sharedIds() }
    val unshared = a.entries().first { it.id !in a.vault!!.sharedIds() && it.password.isNotEmpty() && it.file == null && siteKey(it.host) != null }
    o.biometrics()
    o.quick.saveLocked("toowner.example", "me", "t1", toShared = true)
    o.biometrics()
    o.quick.saveLocked(sharedHost, sharedLogin.username, "edited-by-o", editOf = sharedLogin.username, toShared = true)
    o.biometrics()
    // Not shared with it, so it can't see it; a save naming it anyway is dropped by the owner.
    o.quick.saveLocked(unshared.host, unshared.username, "sneaky", editOf = unshared.username, toShared = true)
    check(o.vaults.sharedSaves().size == 3 && o.store.inboxCount == inboxBefore + 4, "share: Save to shared and a shared Edit go to the owner, not its own vault")
    val pendingBefore = a.vault!!.contents.pending.size
    val (hO3, gO3, _) = shareWith(a, o, answer = null)
    check(hO3 is Outcome.SharedWith && gO3 is Outcome.SharedBy && o.vaults.sharedSaves().isEmpty() &&
        eventually { a.entries().any { it.host == "toowner.example" && it.id in a.vault!!.sharedIds() } },
        "share: the owner takes in the member's new login, shared at once ($hO3 / $gO3)")
    val pend = a.vault!!.contents.pending
    check(pend.size == pendingBefore + 1 && pend.any { it.host == sharedHost && it.password == "edited-by-o" && it.editOf == sharedLogin.username } &&
        pend.none { it.password == "sneaky" } && a.entries().first { it.id == unshared.id }.password == unshared.password,
        "share: the member's Edit of a shared login is a pending save; one naming a login not shared is dropped")
    a.vault!!.contents.pending.filter { it.password == "edited-by-o" }.forEach { a.vault!!.resolve(it, SaveResolution.Reject) }
    o.biometrics()
    val oSites = o.quick.sharedSites()
    check(oSites != null && sharedHost in oSites && "mine.example" !in oSites, "share: the unlocked vault lists the shared sites only (${oSites?.size} sites)")
    o.vaults.leave()
    o.biometrics()
    check(o.quick.lookup(sharedHost).isEmpty() && o.vaults.hasVault() && o.store.inboxCount == inboxBefore + 1,
        "share: Leave removes the shared logins and keeps its own vault and saves")
    // An earlier version kept a member's files in place of the main vault's.
    val e = Device("Pixel E", net)
    e.store.main = n.store.shared; e.store.quick = n.store.sharedQuick; e.store.membership = n.store.membership
    e.vaults.moveMembershipAside()
    check(e.store.main == null && e.store.quick == null && e.store.shared!!.contentEquals(n.store.shared!!) &&
        e.store.sharedQuick != null && e.vaults.isMember() && !e.vaults.hasVault(), "share: an earlier member's files move beside the main vault")
    a.lock(); b.lock()
}

// ------------------------------------------------------------ automatic sync

/**
 * Automatic sync (APP-PROTOCOL.md "Automatic sync"). Discovery is the
 * engine's own SyncAdvertiser / SyncBrowser, fed by [LocalNet] over loopback
 * instead of DNS-SD; every connection, offer, handshake and message is real.
 */
fun autoSyncTest(net: LocalNet) {
    // A connection that ends just as a message goes to all of them: the list is copied whole (toList() throws here).
    val open = java.util.concurrent.CopyOnWriteArrayList<Int>()
    val churn = Thread { repeat(400_000) { open.add(it); open.clear() } }.also { it.start() }
    var copies = 0
    while (churn.isAlive) if (open.snapshot().size <= 1) copies++
    check(copies > 0, "auto: the open connections are listed while they come and go")

    val hub = net.hub("Auto Mac")
    val a = Device("Auto A", net)
    val b = Device("Auto B", net)
    val c = Device("Auto C", net)
    val setUp = setupVault(hub, a, b, "auto")
    // The phones replace the Mac: three engine devices, C is device 1.
    val (hH, hS, hN) = phoneAddDevice(a, b, c, "auto")
    check(setUp && hH == Outcome.AddedDevice(1) && hS is Outcome.Added && hN == Outcome.AddedHere(1),
        "auto: a vault on three phones, C as device 1 ($hH / $hS / $hN)")
    val rosters = listOf(a, b, c).map { it.vaults.mainRoster() }
    check(rosters.all { r -> r != null && r.roster.keys == setOf(1, 2, 3) && r.roster.getValue(1).contentEquals(ownIdentity(c.identity)) &&
        r.roster.getValue(2).contentEquals(ownIdentity(a.identity)) && r.roster.getValue(3).contentEquals(ownIdentity(b.identity)) } &&
        Json.parseObject(String(a.store.mainRoster!!)).keys == setOf("v", "roster", "seq", "seen"),
        "auto: each phone keeps its main vault's roster (public keys) beside the main vault, written when the vault is saved, with when")

    // ---- a third locked phone: its inbox reaches the vault, a device package comes back ----
    c.biometrics()
    c.quick.saveLocked("locked.example", "c", "l0cked")
    check(c.vaults.unsyncedCount() == 1 && c.store.noteCount == 1, "auto: it is one unsynced change, with its note")
    // A login's: the id it will have (from its site and username), the id from its record, and its record id.
    check(c.vaults.seenAndMine()?.second?.size == 3 && c.vaults.news() == 0,
        "news: the locked phone keeps the entry id and record id its save will have, and has no count yet")
    check(unlockBoth(a, b, "auto") && eventually { a.vault!!.ready && b.vault!!.ready }, "auto: A and B unlock with each other")
    Thread.sleep(1_100) // a change in the second C last saved its vault counts as seen
    val kept = a.vault!!.add("kept.example", "k", "k33p", "")
    waitFor("the QR link syncs") { b.entry(kept.id) != null }
    listOf(a, b, c).forEach { it.auto.start() }
    check(eventually { a.auto.instance != null && b.auto.instance != null && c.auto.instance != null } &&
        a.auto.instance!!.matches(Regex("[0-9a-f]{16}")) && net.autoAds.size == 3,
        "auto: the phones advertise auto=1 under a random 16-hex name, the locked one too (for other locked devices)")
    check(eventually { c.store.devicePackage != null && c.store.inboxCount == 0 && c.deviceSynced > 0 },
        "auto: the locked phone got a device package and its inbox items were taken (${c.deviceSynced} syncs)")
    check(c.vaults.unsyncedCount() == 0 && c.store.noteCount == 0, "auto: the hand-over took the notes too: nothing is unsynced")
    // A peer that connects again while its session is up (an orphan of a sync that was restarted): one session per peer stays.
    Thread.sleep(1_000)
    val hostedA = a.auto.home(0)!!.hostedNow(); val hostedB = b.auto.home(0)!!.hostedNow()
    c.auto.home(0)!!.twiceForTest = true
    c.auto.home(0)!!.dialAgainForTest()
    Thread.sleep(3_000)
    c.auto.home(0)!!.twiceForTest = false
    check(hostedA + hostedB >= 1 && a.auto.home(0)!!.hostedNow() <= hostedA && b.auto.home(0)!!.hostedNow() <= hostedB,
        "auto: a second session from the same device ends the older: never two for one vault ($hostedA/$hostedB, now ${a.auto.home(0)!!.hostedNow()}/${b.auto.home(0)!!.hostedNow()})")
    check(eventually { c.vaults.news() == 1 },
        "news: the package says one change from the other devices: the login added on A, not C's own save (${c.vaults.news()})")
    // What that change is: a note sealed to C's quick key, listed under one approval.
    check(eventually { c.vaults.newsNotes().isNotEmpty() } && c.vaults.newsShown() == 1, "news: and C keeps a note of what changed")
    check(throws<NotApprovedException> { c.quick.news() }, "news: the list needs an approval")
    c.biometrics()
    val newsList = c.quick.news()
    check(newsList.changes.size == 1 && newsList.changes[0].kind == "add" && newsList.changes[0].site != null
        && newsList.changes.none { it.site == "locked.example" } && newsList.used.none { it.site == "locked.example" } && newsList.more == 0,
        "news: the list names the login added on A, not C's own save (${newsList.changes.map { "${it.site} ${it.what}" }})")
    check(eventually { a.entries().any { it.host == "locked.example" && it.password == "l0cked" } && b.entries().any { it.host == "locked.example" } },
        "auto: its locked save joined the vault on both unlocked phones")
    check(a.liveAutoLinks().isEmpty() && b.liveAutoLinks().isEmpty(), "auto: the QR link between A and B stays the only link between them")
    check(eventually { a.vault!!.contents.devices.any { it.id.toInt() == 1 && it.syncedAt > 0u } },
        "auto: the host recorded device 1's sync (Settings' device sync times)")
    val added = a.vault!!.add("added.example", "n", "n3w", "")
    val before = c.store.devicePackage
    val added2 = a.vault!!.edit(a.entry(added.id)!!, "added.example", "n", "n3wer", "", true)
    check(eventually { c.store.devicePackage != null && !c.store.devicePackage!!.contentEquals(before) },
        "auto: a change on the unlocked pair sends the locked phone a new package while connected")
    check(eventually { c.vaults.news() == 2 }, "news: a new login and its edit are one more change (${c.vaults.news()})")
    settled { c.store.devicePackage } // both unlocked phones send one
    c.biometrics()
    val got = c.quick.lookup("added.example")
    check(got.map { it.password } == listOf(added2.password) && c.store.devicePackage == null && c.vaults.deviceSeq() > 0,
        "auto: C's next Get opens the package, rebuilds the quick store before the lookup and deletes it (${got.map { it.password }}, waiting ${c.store.devicePackage != null}, seq ${c.vaults.deviceSeq()})")
    c.biometrics()
    check(c.quick.lookup("locked.example").map { it.password } == listOf("l0cked") && run { c.biometrics(); c.quick.lookup("kept.example").size == 1 },
        "auto: and finds everything the vault holds, its own locked save included")
    // ---- Recent opened on an unlocked phone reaches the locked one's Get ----
    val ra = a.vault!!.add("recent.example", "ann", "r-a", "")
    Thread.sleep(1_100) // bob is added later: first in Recent until ann is opened
    a.vault!!.add("recent.example", "bob", "r-b", "")
    check(eventually { c.store.devicePackage != null }, "recent: the new logins send C a package")
    settled { c.store.devicePackage }
    c.biometrics(); c.quick.lookup("recent.example")
    Thread.sleep(1_100) // an open after the adds (each add is a use too)
    a.vault!!.noteUsed(ra.id)
    check(a.vault!!.shareRecent(), "recent: A writes its Recent into the vault")
    check(eventually { c.store.devicePackage != null }, "recent: a Recent change alone sends C a new package")
    settled { c.store.devicePackage }
    c.biometrics()
    val byRecent = c.quick.lookup("recent.example")
    check(byRecent.map { it.username } == listOf("ann", "bob") && byRecent.map { it.recent } == listOf(true, true),
        "recent: C's locked Get lists the login opened on A first, then the one added after it, both marked (${byRecent.map { it.username to it.recent }}, ${ra.id})")
    // ---- codes need two devices (SPEC.md 6.23) ----
    val code = totpFromSecret("JBSWY3DPEHPK3PXP", "Otp", "c")
    val withCode = a.vault!!.add("otp.example", "c", "0tp", "", totp = code)
    check(eventually { c.store.devicePackage != null }, "codes: the change sends C a package")
    settled { c.store.devicePackage }
    c.biometrics()
    val mine = c.quick.lookup("otp.example").single().totp!!
    check(mine.piece.toInt() == 1 && !mine.alone && throws<VultiException.NeedsSecondDevice> { totpCode(mine, 59u) },
        "codes: the locked phone's package holds its own piece (device 1), which alone gives no code")
    check(c.auto.sendCodePiece("otp.example", "c", mine) &&
        eventually { listOf(a, b).all { d -> d.codePieces.any { it.first == "otp.example" && it.second == "c" && it.third == mine } } },
        "codes: after its Get the locked phone sends its piece to the vault's devices that are here")
    Thread.sleep(1_000)
    check(c.auto.codesUnacked == 1, "codes: a device that only got the piece has not acknowledged it: it is not shown yet")
    check(a.codePieces.size == 1 && b.codePieces.size == 1, "codes: and shows it once (${a.codePieces.size}, ${b.codePieces.size})")
    a.auto.codeShown("otp.example", "c")
    Thread.sleep(1_000)
    check(c.auto.codesUnacked == 1, "codes: shown on A, it still waits for B")
    b.auto.codeShown("otp.example", "c")
    check(eventually { c.auto.codesUnacked == 0 }, "codes: shown on every other device, it is done")
    // Sent while no other device is here: it goes when each one comes, until each has shown it.
    a.auto.stop(); b.auto.stop()
    Thread.sleep(2_000)
    check(!c.auto.sendCodePiece("otp.example", "c", mine) && c.auto.codesUnacked == 1,
        "codes: with no device here, the piece waits for an acknowledgement")
    a.auto.start()
    check(eventually { a.codePieces.size == 2 }, "codes: a device that comes back gets it")
    a.auto.codeShown("otp.example", "c")
    Thread.sleep(2_000)
    check(c.auto.codesUnacked == 1 && a.codePieces.size == 2, "codes: shown on A, it waits for B; A does not show it twice (${a.codePieces.size})")
    b.auto.start()
    check(eventually { b.codePieces.size == 2 }, "codes: B, back later, still gets it")
    b.auto.codeShown("otp.example", "c")
    check(eventually { c.auto.codesUnacked == 0 }, "codes: and once B shows it, it is not sent again")
    Thread.sleep(2_000)
    check(a.codePieces.size == 2 && b.codePieces.size == 2, "codes: an acknowledged piece is not sent again (${a.codePieces.size}, ${b.codePieces.size})")
    val aPiece = a.vault!!.codePieces(listOf(a.entry(withCode.id)!!), 2).single().totp!!
    check(totpCode(totpJoin(mine, aPiece), 59u).code == totpCode(code, 59u).code && aPiece.piece.toInt() == 2,
        "codes: with a second device's piece it is the code")
    // ---- the code sent back: a code field waits on the device that did the Get (Send code) ----
    run {
        val shownA = a.codePieces.size
        val backId = c.auto.askCodeBack("otp.example", "c", mine)!!
        check(eventually { backId in a.backPieces && backId in b.backPieces } && a.codePieces.size == shownA + 1,
            "send code: a piece sent with the ask arrives so on each device, and shows as any piece does")
        check(c.auto.codeBack(backId)?.state == MyAsk.State.ASKING && c.auto.codeBack("nope") == null,
            "send code: the asker waits; an id it did not send is not one of its own")
        check(!a.auto.giveCodeBack(backId, aPiece) && a.auto.giveCodeBack(backId, code),
            "send code: only a whole code is sent, never a piece")
        check(eventually { c.auto.codeBack(backId)?.state == MyAsk.State.GIVEN }, "send code: the code comes back to the device that asked")
        val got = c.auto.codeBack(backId)!!
        check(got.code == totpCode(code, (got.untilSec - 1).toULong()).code && got.next == totpCode(code, got.untilSec.toULong()).code &&
            backId in c.codeBacks, "send code: the current code with its end, and the next period's (${got.code})")
        b.auto.denyCodeBack(backId)
        Thread.sleep(500)
        check(c.auto.codeBack(backId)?.state == MyAsk.State.GIVEN, "send code: a code is not undone by a later Deny elsewhere")
        val denyId = c.auto.askCodeBack("otp.example", "c", mine)!!
        check(eventually { denyId in b.backPieces }, "send code: another ask arrives")
        b.auto.denyCodeBack(denyId)
        check(eventually { c.auto.codeBack(denyId)?.state == MyAsk.State.DECLINED }, "send code: Deny tells the asker there is no code")
        check(c.auto.askCodeBack("otp.example", "c", code) == null, "send code: a whole code is never asked for")
        // A card's CVV: Show CVV on B shows it there, and on C, whose Get asked; on no other device.
        val whole = uniffi.vulti_ffi.totpFixedValue("123")!!
        val cPiece = whole.copy(secret = mine.secret, piece = 1u)
        check(!b.auto.showThere(whole, cPiece), "cvv: with no piece here, nothing is sent")
        fun visas(d: Device) = d.codePieces.count { it.first == "Visa Gold" }
        c.auto.sendCodePiece("Visa Gold", "C", cPiece, both = true)
        check(eventually { visas(a) == 1 && visas(b) == 1 } && c.auto.shownThere(cPiece) == null, "cvv: C's Get reaches A and B; C has no CVV yet")
        check(!b.auto.showThere(cPiece, cPiece) && b.auto.showThere(whole, cPiece), "cvv: only the value is sent, never a piece")
        b.auto.codeShown("Visa Gold", "C")
        check(eventually { c.auto.shownThere(cPiece)?.let { it.code == "123" && it.left == null } == true }, "cvv: Show CVV on B shows it on the device that asked")
        Thread.sleep(500)
        check(a.auto.shownThere(cPiece) == null, "cvv: and on no other device")
        c.auto.sendCodePiece("Visa Gold", "C", cPiece, both = true)
        check(c.auto.shownThere(cPiece) == null, "cvv: a new Get asks again")
        check(eventually { visas(a) == 2 && visas(b) == 2 }, "cvv: and reaches them again")
        listOf(a, b).forEach { it.auto.codeShown("Visa Gold", "C") }
        // And a 2FA code: the current one and the next, never the secret.
        val seenB = b.codePieces.size
        c.auto.sendCodePiece("otp.example", "c", mine, both = true)
        check(eventually { b.codePieces.size == seenB + 1 } && c.auto.shownThere(mine) == null, "both: a Get's piece arrives as any piece does")
        check(b.auto.showThere(code, mine), "both: Show code on B answers the device that asked")
        b.auto.codeShown("otp.example", "c")
        check(eventually { c.auto.shownThere(mine) != null }, "both: and the code shows there too")
        val there = c.auto.shownThere(mine)!!
        val now = System.currentTimeMillis() / 1000
        check(there.left!! in 1..30 && listOf(-30L, 0L, 30L).any { totpCode(code, (now + it).toULong()).code == there.code }, "both: with its seconds left (${there.left})")
        a.auto.codeShown("otp.example", "c")
        // An iPhone's AutoFill sheet: no session, so its connection stays open and the answer goes over it.
        val sheetId = java.util.UUID.randomUUID().toString()
        val sheetPiece: Map<String, Any?> = mapOf("t" to "code_piece", "id" to sheetId, "host" to "otp.example", "username" to "c",
            "totp" to codePieceJson(mine), "back" to true)
        val answer = java.util.concurrent.CompletableFuture<Map<String, Any?>?>()
        kotlin.concurrent.thread { answer.complete(c.auto.askOnScanOnly(sheetPiece, 15_000)) }
        check(eventually { sheetId in a.backPieces || sheetId in b.backPieces }, "send code: a sheet's piece arrives on a connection of its own, with the ask")
        Thread.sleep(300) // the connection is kept by now
        val giver = if (sheetId in a.backPieces) a else b
        check(giver.auto.giveCodeBack(sheetId, code), "send code: Send code for the sheet's piece")
        val back = answer.get(20, java.util.concurrent.TimeUnit.SECONDS)
        check(back != null && back["id"] == sheetId && (back["code"] as? String)?.length == 6 && back["until"] is Number,
            "send code: and the code goes back over the sheet's own connection ($back)")
        // As after any piece: shown here, so nothing waits to go on the sections below.
        a.auto.codeShown("otp.example", "c"); b.auto.codeShown("otp.example", "c")
        check(eventually { c.auto.codesUnacked == 0 }, "send code: shown on every other device, the pieces are done")
        listOf(a, b).forEach { it.auto.forgetBack() }
    }
    check(throws<NotApprovedException> { c.quick.codeWith("otp.example", "c", aPiece) }, "codes: Show code needs this device's own approval")
    c.biometrics()
    val shown = c.quick.codeWith("otp.example", "c", aPiece)
    check(shown != null && shown.piece.toInt() == 0 && totpCode(shown, 59u).code == totpCode(code, 59u).code,
        "codes: Show code on the locked phone joins its own piece with the other device's")
    c.biometrics()
    check(c.quick.codeWith("otp.example", "c", mine) == null && run { c.biometrics(); c.quick.codeWith("otp.example", "nobody", aPiece) == null },
        "codes: its own piece twice, or another login, is no code")
    check(!c.auto.sendCodePiece("otp.example", "c", code), "codes: a whole code is never sent")
    val alone = a.vault!!.edit(a.entry(withCode.id)!!, "otp.example", "c", "0tp", "", true, code.copy(alone = true))
    check(eventually { c.store.devicePackage != null }, "codes: Code on one device sends C a package")
    settled { c.store.devicePackage }
    c.biometrics()
    check(c.quick.lookup("otp.example").single().totp == alone.totp && totpCode(alone.totp!!, 59u).code == totpCode(code, 59u).code,
        "codes: a code kept on one device alone is whole there, as before")

    // The home Get answers from what arrived (one key operation, to open it) and rebuilds the store after.
    val added3 = a.vault!!.edit(a.entry(added.id)!!, "added.example", "n", "n3west", "", true)
    check(eventually { c.store.devicePackage != null }, "auto: another change sends another package")
    settled { c.store.devicePackage }
    c.key.slowMs = 150 // a slow hardware key: the rebuild is many operations
    c.biometrics()
    val t0 = System.currentTimeMillis()
    val home = c.quick.find("added")
    val tookMs = System.currentTimeMillis() - t0
    val rebuildingThen = c.store.devicePackage != null
    c.quick.settled()
    c.key.slowMs = 0
    check(home.map { it.password } == listOf(added3.password) && tookMs < 150 * 3 && rebuildingThen && c.store.devicePackage == null,
        "auto: a home Get answers from the package before the store is rebuilt, which follows (${home.map { it.password }}, ${tookMs} ms, waiting then $rebuildingThen, now ${c.store.devicePackage != null})")
    c.biometrics()
    check(c.quick.lookup("added.example").map { it.password } == listOf(added3.password) && run { c.biometrics(); c.quick.lookup("kept.example").size == 1 },
        "auto: the rebuilt store then answers the same")
    // An older package (seq not above the last used) is deleted unopened.
    // C stops syncing meanwhile, so a real new package cannot replace the planted one.
    c.auto.stop()
    val stale = sealDevicePackage(c.key.publicKey, DevicePackage(vaultMark(c.store.main!!), 5u, emptyList()))
    c.store.devicePackage = stale
    c.biometrics()
    check(c.quick.lookup("kept.example").size == 1 && c.store.devicePackage == null, "auto: a package not newer than the last one used is dropped, the store kept")
    val alien = sealDevicePackage(c.key.publicKey, DevicePackage("0123456789abcdef", (nowSeconds() + 100).toULong(), emptyList()))
    c.store.devicePackage = alien
    c.biometrics()
    check(c.quick.lookup("kept.example").size == 1 && c.store.devicePackage == null, "auto: a package for another vault's mark is dropped, the store kept")
    c.auto.start()

    // ---- two unlocked devices auto-link (the lower id connects) ----
    a.link!!.bye()
    check(eventually { a.link?.linked == false && b.link?.linked == false }, "auto: A and B leave their QR link, both still unlocked")
    a.auto.setUnlocked(a.vault, null); b.auto.setUnlocked(b.vault, null)
    check(eventually { a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1 },
        "auto: the two unlocked phones link by themselves (${a.liveAutoLinks().size} / ${b.liveAutoLinks().size})")
    Thread.sleep(800) // longer than the higher id's wait
    check(a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1 && a.liveAutoLinks()[0].peerId == 3 && b.liveAutoLinks()[0].peerId == 2,
        "auto: exactly one link between them, not two")
    val viaAuto = b.vault!!.add("auto-linked.example", "x", "x1", "")
    check(eventually { a.entry(viaAuto.id) != null } && eventually { a.liveAutoLinks()[0].syncedAtMs > 0 },
        "auto: the automatic link syncs like an unlock's link (Synced <time>)")
    check(eventually { c.deviceSynced > 0 && c.store.devicePackage != null }, "auto: the locked phone reconnected to the new hosts")
    // Dials turned away while an old link was still closing must not leave the next one to a long wait.
    a.auto.stop(); b.auto.stop()
    check(eventually { a.liveAutoLinks().isEmpty() && b.liveAutoLinks().isEmpty() }, "auto: A and B in the background: their link ends")
    val closing = listOf(a.auto.home(0)!!.holdLinkForTest(3), b.auto.home(0)!!.holdLinkForTest(2))
    a.auto.start(); b.auto.start()
    Thread.sleep(5_000) // several tries, each turned away: the wait between them would be 4 s and more by now
    check(a.liveAutoLinks().isEmpty() && b.liveAutoLinks().isEmpty(), "auto: back, but the old link is not gone yet: no second one")
    closing.forEach { it() }
    check(eventually(2_000) { a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1 },
        "auto: once it is gone they link again shortly, however often they were turned away (${a.liveAutoLinks().size} / ${b.liveAutoLinks().size})")

    // ---- a code shown for another device: the others' cameras open (scan_ask) ----
    val scan = a.auto.scanAsk("export", a.name)
    check(eventually { b.scanAsks.toList() == listOf(Triple(scan, "export", a.name)) },
        "auto: A shows a code for another device; B, linked, is told to open its camera (scan_ask) (${b.scanAsks})")
    check(eventually { c.scanAsks.any { it.first == scan } }, "auto: so is C, locked, on a session with A")
    Thread.sleep(800)
    check(b.scanAsks.size == 1 && c.scanAsks.count { it.first == scan } == 1 && a.scanAsks.isEmpty(),
        "auto: each device takes an ask once, and the asking device is not asked")
    a.auto.scanAskEnd(scan)
    check(eventually { scan in b.scanEnds }, "auto: A's code is gone (scan_ask_end): B closes the camera it opened")
    // While A shows its code it takes no new automatic sessions: the ask goes on connections of its own.
    a.auto.paused = true
    val scan2 = a.auto.scanAsk("unlock", a.name)
    check(eventually { c.scanAsks.any { it.first == scan2 } && b.scanAsks.any { it.first == scan2 } },
        "auto: A paused for its code; its ask still reaches C, locked, and B on connections of their own (scan-only)")
    a.auto.scanAskEnd(scan2)
    check(eventually { scan2 in c.scanEnds }, "auto: and its end, the same way")
    a.auto.paused = false; a.auto.refresh()

    // ---- a member gets updates without scanning, and its save reaches the owner ----
    val m = Device("Auto M", net, windowMs = 14_000)
    a.vault!!.setShared(a.entry(kept.id)!!, true)
    val (hm, gm, askedM) = shareWith(a, m)
    check(askedM == "Auto M" && hm is Outcome.SharedWith && gm is Outcome.SharedBy && m.vaults.isMember(), "auto: M joins by the share QR once ($hm / $gm)")
    m.auto.start()
    check(eventually { m.memberUpdated >= 2 }, "auto: M connects to both owner phones by itself and is updated (${m.memberUpdated})")
    val updates = m.memberUpdated
    // The owners' tracking of those updates (one state record, like an edited entry) is in on both
    // first: a state written on B in the same second as A's Share below could win over it.
    val mId = m.vaults.membership()!!.member
    check(eventually { listOf(a, b).all { d -> d.vault!!.sharedState().members.first { it.id == mId }.synced == d.vault!!.currentSharedDigest(mId) } &&
        a.vault!!.contents.shared?.updatedAt == b.vault!!.contents.shared?.updatedAt },
        "auto: both owner phones record M's updates (Up to date) before anything else changes")
    settled { b.vault!!.contents.shared?.updatedAt?.toString()?.toByteArray() } // and no tracking write is still on its way
    a.vault!!.setShared(a.entry(added.id)!!, true)
    check(eventually { m.memberUpdated > updates && m.store.waitingShare != null }, "auto: a change to what is shared reaches M while connected, stored sealed")
    settled { m.store.waitingShare } // both owner phones send one
    // A device that has not yet synced the change sends later, with a later seq but older content: it must not replace it.
    val waitingNow = m.store.waitingShare
    val held = WaitingShare.from(waitingNow)!!
    check(held.version > 0 && !m.vaults.storeWaitingShare(byteArrayOf(1, 2, 3), held.version - 1, nowSeconds() + 1000) &&
        m.store.waitingShare.contentEquals(waitingNow),
        "auto: a later package with older content (lower version) does not replace the waiting one (version ${held.version})")
    check(!m.vaults.storeWaitingShare(byteArrayOf(1, 2, 3), held.version, held.seq) && m.store.waitingShare.contentEquals(waitingNow),
        "auto: nor does one of the same version and seq")
    m.biometrics()
    val gotM = m.quick.lookup("added.example").map { it.password }
    check(gotM == listOf(added3.password) && m.store.waitingShare == null,
        "auto: M's next Get opens the waiting package first and finds the newly shared login ($gotM, waiting ${m.store.waitingShare != null})")
    val memberId = m.vaults.membership()!!.member
    check(eventually { a.vault!!.sharedState().members.first { it.id == memberId }.let { it.lastSeen > 0u && it.synced == a.vault!!.currentSharedDigest(memberId) } },
        "auto: the owner records Last connected and Up to date, as for a scan")
    m.biometrics()
    m.quick.saveLocked("member.example", "mm", "m3mber")
    check(m.vaults.unsyncedCount() == 1 && m.store.noteCount == 1, "auto: the member's save is its one unsynced change")
    m.auto.stop(); m.auto.start() // the next appearance delivers it
    check(eventually { a.entries().any { it.host == "member.example" } && m.store.inboxCount == 0 },
        "auto: M's locked save reaches the owner with no scan, and leaves M's inbox")
    check(m.vaults.unsyncedCount() == 0 && m.store.noteCount == 0, "auto: delivered by itself, its note went with it")
    check(m.approvals == 3, "auto: M was never asked for anything by automatic sync (${m.approvals} approvals, all its own Gets and Adds)")

    // ---- a shared file's blob comes by itself ("Files for a member") ----
    val manualBytes = randomBytes(300_000)
    val manual = a.vault!!.addFile("manual", "manual.pdf", "application/pdf", manualBytes, "")
    val ledger = a.vault!!.addFile("ledger", "ledger.txt", "text/plain", "not shared".toByteArray(), "")
    a.vault!!.setShared(manual, true)
    check(eventually { m.store.memberBlobs.keys == setOf(manual.file!!.blob) } && m.store.blobs.isEmpty(),
        "auto: a newly shared file's blob reaches M with no scan, into member/blobs and not its own blob store")
    settled { m.store.waitingShare }
    m.biometrics()
    val gotManual = m.quick.find("manual").singleOrNull()
    check(gotManual != null && gotManual.shared && gotManual.id == manual.id && gotManual.file == "manual.pdf" && gotManual.fileRef != null &&
        m.quick.openSharedFile(gotManual.fileRef!!)?.contentEquals(manualBytes) == true,
        "auto: M's next Get finds the shared file and opens it to the same bytes, with no unlock")
    m.biometrics()
    check(m.quick.find("ledger").isEmpty() && ledger.file!!.blob !in m.store.memberBlobs.keys, "auto: a file that is not shared never reaches M")
    m.quick.settled()
    a.vault!!.setShared(a.entry(manual.id)!!, false)
    check(eventually { m.store.waitingShare != null }, "auto: Stop sharing the file sends M a new package")
    settled { m.store.waitingShare }
    check(m.store.memberBlobs.size == 1, "auto: a stored package deletes nothing yet")
    m.biometrics()
    check(m.quick.find("manual").isEmpty() && run { m.quick.settled(); m.store.memberBlobs.isEmpty() },
        "auto: the Get that opens it no longer finds the file, and its blob is deleted")
    a.vault!!.delete(a.entry(manual.id)!!); a.vault!!.delete(a.entry(ledger.id)!!)

    // ---- a member asks for a code (SPEC.md 6.30) ----
    val askTotp = parseOtpauth("otpauth://totp/Asked:ask?secret=JBSWY3DPEHPK3PXP&issuer=Asked")
    check(codeToSend(askTotp, 1_000_000_047L) == GivenCode(totpCode(askTotp, 1_000_000_047uL).code, totpCode(askTotp, 1_000_000_050uL).code,
        1_000_000_050L, 30L, 3L), "ask: Send code gives the current code, the next one and the seconds left")
    val asked = a.vault!!.add("asked.example", "ask", "4sked", "", totp = askTotp)
    val unshared = a.vault!!.add("private.example", "p", "pr1v", "", totp = askTotp)
    a.vault!!.setShared(asked, true)
    check(eventually { b.vault!!.sharedCodeLogins().contains("asked.example" to "ask") && m.memberUpdated > 0 },
        "ask: a shared login with a code, on both owner phones")
    val ask1 = m.auto.askCode("asked.example", "ask")!!
    check(eventually { listOf(a, b).all { d -> d.codeAsks.any { it.id == ask1 && it.member == "Auto M" && it.host == "asked.example" } } },
        "ask: both unlocked owner phones show M's ask, with M's name")
    check(m.auto.askCode("asked.example", "ask") == ask1, "ask: the same login asked again while waiting is the same ask")
    val now1 = nowSeconds()
    val code1 = totpCode(asked.totp!!, now1.toULong())
    check(a.auto.giveCode(ask1, code1.code, now1 + code1.secondsRemaining.toLong(), code1.period.toLong()),
        "ask: A's Send code (unlocked: the vault's code)")
    check(eventually { m.auto.myAsk(ask1)?.state == MyAsk.State.GIVEN }, "ask: M gets the code")
    // The app is told just after the ask has its answer.
    check(m.auto.myAsk(ask1)!!.current(now1)?.first == code1.code && eventually { m.answers.any { it.id == ask1 } } && m.answers.count { it.id == ask1 } == 1,
        "ask: the code is the login's current one, answered once (${m.answers.count { it.id == ask1 }})")
    check(eventually { ask1 in b.asksDone } && b.auto.memberAsks().none { it.id == ask1 }, "ask: answered on A, the ask leaves B")
    check(eventually { a.vault!!.contents.activity.any { it.kind == "code_given" && it.site == "asked.example" && it.name == "Auto M" } },
        "ask: A's activity log says the code went to M")
    check(!a.auto.giveCode(ask1, code1.code, now1 + 30, 30), "ask: an answered ask cannot be answered again")

    val ask2 = m.auto.askCode("asked.example", "ask")!!
    check(ask2 != ask1 && eventually { listOf(a, b).all { d -> d.codeAsks.any { it.id == ask2 } } }, "ask: a new ask after the answer, on both phones")
    a.auto.stop() // A is away (in the background) when B answers
    check(b.auto.declineAsk(ask2) && eventually { m.auto.myAsk(ask2)?.state == MyAsk.State.DECLINED }, "ask: B's Decline reaches M")
    Thread.sleep(500)
    check(ask2 !in a.asksDone, "ask: A, away, has not heard yet")
    a.auto.start()
    check(eventually { ask2 in a.asksDone } && a.auto.memberAsks().none { it.id == ask2 },
        "ask: back, A gets code_ask_done again and the ask leaves A")

    // ---- declined on a phone that had the ask only from A: the member itself reaches a phone of the vault later ----
    fun declinedBeforeMemberCame(then: Device, what: String) {
        m.auto.stop()
        check(eventually { listOf(a, b, c).all { it.auto.instance != null } }, "ask: the three phones advertise")
        net.finds["Auto M"] = setOf(a.auto.instance!!)
        m.auto.start()
        val ask = m.auto.askCode("asked.example", "ask")!!
        check(eventually { listOf(a, b, c).all { d -> d.auto.memberAsks().any { it.id == ask } } }, "ask: M reaches only A, which passes the ask on to B and C")
        a.auto.stop()
        check(b.auto.declineAsk(ask) && eventually { ask in c.asksDone }, "ask: B declines it, and C hears so")
        check(m.auto.myAsk(ask)?.state == MyAsk.State.ASKING, "ask: M, away from B and C, has not heard")
        m.auto.stop()
        net.finds["Auto M"] = setOf(then.auto.instance!!)
        m.auto.start()
        check(eventually { m.auto.myAsk(ask)?.state == MyAsk.State.DECLINED }, what)
        m.auto.stop()
        net.finds.remove("Auto M")
        a.auto.start(); m.auto.start()
        check(eventually { ask in a.asksDone }, "ask: A, back, drops it")
    }
    declinedBeforeMemberCame(b, "ask: M asks B after B declined, and hears the decline")
    declinedBeforeMemberCame(c, "ask: M asks C after B declined, and hears the decline from C")

    // ---- a code sent on B before the member itself came there goes only to that member, for that login, while it has the share ----
    val twin = a.vault!!.add("twin.example", "ask", "tw1n", "", totp = askTotp)
    a.vault!!.setShared(twin, true)
    check(eventually { b.vault!!.sharedCodeLogins().contains("twin.example" to "ask") }, "ask: another shared login with a code")
    fun reach(d: Device) { m.auto.stop(); net.finds["Auto M"] = setOf(d.auto.instance!!); m.auto.start() }
    /** M asks through A alone, then A goes and B sends the code: the ask's id. */
    fun givenBeforeMemberCame(): String {
        check(eventually { listOf(a, b).all { it.auto.instance != null } }, "ask: A and B advertise")
        reach(a)
        val ask = m.auto.askCode("asked.example", "ask")!!
        // On both: a connection M began before `reach` may bring the ask to B first, and A, gone before it has it, has nothing to close.
        check(eventually { listOf(a, b).all { d -> d.auto.memberAsks().any { it.id == ask } } }, "ask: on A, and passed on to B")
        m.auto.stop(); a.auto.stop()
        check(b.auto.giveCode(ask, "123456", nowSeconds() + 300, 30), "ask: B sends the code while M is away")
        return ask
    }
    val asker = m.vaults.membership()!!.member
    val withheld = givenBeforeMemberCame()
    b.vault!!.setOwnChoice(asker, true); b.vault!!.setShared(asked, false, asker)
    check("asked.example" to "ask" in b.vault!!.sharedCodeLogins() && "asked.example" to "ask" !in b.vault!!.sharedCodeLogins(asker),
        "ask: the login is no longer shared with M, though others would get it")
    reach(b)
    Thread.sleep(2_000)
    check(m.auto.myAsk(withheld)?.state == MyAsk.State.ASKING, "ask: M, with the share gone, does not get the code")
    b.vault!!.setOwnChoice(asker, false)
    reach(b)
    check(eventually { m.auto.myAsk(withheld)?.state == MyAsk.State.GIVEN } && m.auto.myAsk(withheld)!!.code == "123456", "ask: shared again, it does")
    m.auto.stop(); a.auto.start()
    check(eventually { withheld in a.asksDone }, "ask: A hears it was answered")
    // B's last choice, not the one A had before B's: B's changes come one by one, and an ask in between is dropped.
    check(eventually { a.vault!!.sharedState().updatedAt == b.vault!!.sharedState().updatedAt && "asked.example" to "ask" in a.vault!!.sharedCodeLogins(asker) },
        "ask: and that the login is shared with M again")
    val other = givenBeforeMemberCame()
    m.auto.askCode("twin.example", "ask", "", other)
    reach(b)
    Thread.sleep(2_000)
    check(m.auto.myAsk(other)?.let { it.host == "twin.example" && it.state == MyAsk.State.ASKING } == true, "ask: the same id for another login does not get the code")
    m.auto.stop(); a.auto.start()
    check(eventually { other in a.asksDone }, "ask: A hears that too")
    net.finds.remove("Auto M")
    m.auto.start()
    a.vault!!.delete(a.entry(twin.id)!!)

    val stray = m.auto.askCode("private.example", "p")!!
    Thread.sleep(1_000)
    check(listOf(a, b).none { d -> d.codeAsks.any { it.id == stray } }, "ask: a login not shared with M is never shown")
    check(listOf(a, b).none { d -> d.codeAsks.any { it.host == unshared.host } }, "ask: nor anything about it")

    askFirstTest(net, a, b, c, m, askTotp)

    // ---- a guest the host turns away during a QR session tries again ----
    m.biometrics()
    m.quick.saveLocked("retry.example", "r", "r3try")
    // A hosts a QR session; so, for the test, do the other hosts: automatic guests are closed before the offer.
    listOf(a, b, c).forEach { it.auto.paused = true }
    m.auto.stop(); m.auto.start()
    Thread.sleep(800)
    check(m.store.inboxCount == 1, "auto: while A shows a QR, M is turned away and keeps its save")
    listOf(a, b, c).forEach { it.auto.paused = false }
    check(eventually { a.entries().any { it.host == "retry.example" } && m.store.inboxCount == 0 },
        "auto: M tries again once A's QR session ends, with no new appearance, and its save arrives")

    // ---- a stranger (unpinned) is refused ----
    val s = Device("Stranger", net)
    s.store.main = c.store.main
    s.store.mainRoster = MainRoster(mapOf(1 to ownIdentity(SoftwareIdentity()), 2 to ownIdentity(a.identity), 3 to ownIdentity(s.identity))).toBytes()
    val devicesBefore = a.vault!!.contents.devices.size
    s.auto.start()
    Thread.sleep(1_000)
    check(s.store.devicePackage == null && s.deviceSynced == 0 && a.vault!!.contents.devices.size == devicesBefore,
        "auto: a device not in the vault's roster is refused at the handshake")
    s.auto.stop()

    // ---- a QR unlock still works while automatic sync runs ----
    a.lock()
    check(eventually { b.liveAutoLinks().isEmpty() }, "auto: A locks; its automatic link ends")
    check(eventually { a.deviceSynced > 0 }, "auto: A, now locked, syncs with B as a locked device")
    c.auto.paused = true // C hosts a QR session: it comes first
    c.qrs.clear()
    val hq2 = c.host("auto")
    val qr2 = c.qrs.next()
    val gq2 = a.scan(qr2)
    val hq2o = hq2.next(); val gq2o = gq2.next()
    c.auto.paused = false
    check(net.autoAds.isNotEmpty() && c.adopt(hq2o) && a.adopt(gq2o) && eventually { a.entry(viaAuto.id) != null && c.entry(viaAuto.id) != null },
        "auto: a QR unlock works while automatic hosts are on the network (the guest gets past them) ($hq2o / $gq2o)")

    // ---- an owner in its decoy vault answers sync_none; the device and the member keep everything ----
    // As Lock's "Update quick access" does: the new site (asked.example) is in each quick store before it locks.
    listOf(a, b).forEach { d -> d.quick.noteEntries(d.vault!!.vaultBytes, d.entries(), d.vault); d.biometrics(); d.quick.rebuildIfApproved() }
    listOf(a, b, c).forEach { it.lock() }
    check(eventually { net.autoAds.size == 3 }, "auto: every phone, locked, still advertises (for the other locked phones)")

    // ---- a member's ask with every owner device locked: two of them answer (SPEC.md 6.30) ----
    listOf(a, b).forEach { it.codeAsks.clear() }
    val ask3 = m.auto.askCode("asked.example", "ask")!!
    check(eventually { listOf(a, b).all { d -> d.codeAsks.any { it.id == ask3 } } }, "ask, locked: both locked owner phones show M's ask")
    a.biometrics()
    val aAskPiece = a.quick.lookup("asked.example").single { it.username == "ask" }.totp!!
    // False while A is between two sessions: the piece then goes on the next one.
    check(aAskPiece.piece.toInt() != 0 && eventually { a.auto.sendAskPiece(ask3, aAskPiece) }, "ask, locked: A's Send code sends its piece with the ask")
    check(eventually { b.askPieces.any { it.first.id == ask3 && it.second == aAskPiece } }, "ask, locked: B asks for its own approval with A's piece")
    b.biometrics()
    val joinedAsk = b.quick.codeWith("asked.example", "ask", b.auto.askPiece(ask3)!!)!!
    val now3 = nowSeconds()
    val code3 = totpCode(joinedAsk, now3.toULong())
    check(code3.code == totpCode(askTotp, now3.toULong()).code && b.auto.giveCode(ask3, code3.code, now3 + code3.secondsRemaining.toLong(), code3.period.toLong()),
        "ask, locked: B joins the two pieces into the login's code and sends it")
    check(eventually { m.auto.myAsk(ask3)?.state == MyAsk.State.GIVEN && m.auto.myAsk(ask3)!!.code == code3.code }, "ask, locked: M gets the code")
    check(eventually { ask3 in a.asksDone } && a.auto.memberAsks().none { it.id == ask3 } && eventually { a.auto.codesUnacked == 0 },
        "ask, locked: the ask leaves A, and A's piece is not sent again")
    // Rate: 10 an hour per member and device. A took 7 (ask1 to ask3, and the four only it was reached for); the stray one was not taken, so not counted.
    // B and C are away for the next three, so that B has taken fewer (each owner device the member reaches takes an ask).
    listOf(b, c).forEach { it.auto.stop() }
    val more = (1..3).map { i ->
        val id = m.auto.askCode("asked.example", "ask")!!
        check(eventually { a.codeAsks.any { it.id == id } }, "ask: ask ${7 + i} of the hour reaches A")
        a.auto.declineAsk(id)
        check(eventually { m.auto.myAsk(id)?.state == MyAsk.State.DECLINED }, "ask: and is declined")
        id
    }
    listOf(b, c).forEach { it.auto.start() }
    val eleventh = m.auto.askCode("asked.example", "ask")!!
    check(eleventh !in more && eventually { b.codeAsks.any { it.id == eleventh } }, "ask: the 11th reaches B, which has taken fewer")
    // A takes no more from M this hour, but B passes the ask on to the owner's other devices.
    check(eventually { a.codeAsks.any { it.id == eleventh && it.member == "Auto M" && it.host == "asked.example" } },
        "ask, passed on: A, at its 10 from M this hour, still shows the 11th: B passed it on")
    b.auto.declineAsk(eleventh)
    check(eventually { m.auto.myAsk(eleventh)?.state == MyAsk.State.DECLINED }, "ask: B answers it")
    check(eventually { eleventh in a.asksDone } && a.auto.memberAsks().none { it.id == eleventh }, "ask, passed on: and it leaves A")

    // ---- passed on to a device that was away: it shows the ask when it comes back, and answers it through B ----
    a.auto.stop()
    val away = m.auto.askCode("asked.example", "ask")!!
    check(eventually { b.codeAsks.any { it.id == away } }, "ask, passed on: M's ask reaches B while A is away")
    Thread.sleep(500)
    check(a.codeAsks.none { it.id == away }, "ask, passed on: A, away, has not seen it")
    a.auto.start()
    check(eventually { a.codeAsks.any { it.id == away } }, "ask, passed on: back within the ask's 2 minutes, A shows it")
    check(a.auto.declineAsk(away) && eventually { m.auto.myAsk(away)?.state == MyAsk.State.DECLINED },
        "ask, passed on: A's answer reaches M through B, which holds M's session")
    check(eventually { away in b.asksDone } && b.auto.memberAsks().none { it.id == away }, "ask, passed on: and the ask leaves B")

    c.biometrics()
    c.quick.saveLocked("waits.example", "w", "w8")
    val cPackage = c.store.devicePackage
    val cQuick = c.store.quick!!.copyOf()
    val mMember = m.vaults.membership()!!
    val mQuick = m.store.sharedQuick!!.copyOf()
    val mUpdated = m.memberUpdated
    check(unlockBoth(a, b, "not auto") && a.vault!!.isDecoy && eventually { a.vault!!.ready }, "auto: A and B open the decoy vault")
    check(eventually { net.autoAds.size == 3 }, "auto: the decoy vault advertises like any vault (and the locked C)")
    // Counted from here: while all three were locked, C carried with A and B (Synced).
    val cSynced = c.deviceSynced
    Thread.sleep(1_500)
    check(c.store.inboxCount == 1 && c.deviceSynced == cSynced && c.store.devicePackage.contentEquals(cPackage) && c.store.quick!!.contentEquals(cQuick) &&
        a.entries().none { it.host == "waits.example" },
        "auto: the locked phone gets sync_none from the decoy: nothing taken, nothing stored, nothing shown")
    check(m.vaults.membership()!!.let { it.member == mMember.member && it.seq == mMember.seq } && m.store.sharedQuick!!.contentEquals(mQuick) &&
        m.memberUpdated == mUpdated && m.vaults.isMember(), "auto: the real vault's member keeps everything too")
    a.lock(); b.lock()

    // ---- a removed member gets share_removed ----
    check(unlockBoth(a, b, "auto") && eventually { a.vault!!.ready && b.vault!!.ready }, "auto: the real vault again")
    check(eventually { c.store.inboxCount == 0 && a.entries().any { it.host == "waits.example" } }, "auto: and now the locked phone's save is taken")
    check(eventually { m.memberUpdated > mUpdated }, "auto: and the member is updated again")
    a.vault!!.removeMember(memberId)
    check(eventually { !m.vaults.isMember() && m.noLongerShared > 0 && m.store.waitingShare == null && m.store.sharedQuick == null },
        "auto: a member removed while connected is told share_removed and leaves")
    m.biometrics()
    check(m.quick.lookup("kept.example").isEmpty(), "auto: and Get finds nothing after leaving")

    // ---- a member removed and added again on A, meeting B, which has heard of neither: not told it was removed ----
    val (hf, gf, _) = shareWith(a, m)
    m.auto.stop(); m.auto.start() // a member now: it looks for the owner's devices at once
    val firstId = m.vaults.membership()?.member ?: ""
    check(hf is Outcome.SharedWith && gf is Outcome.SharedBy && eventually { b.vault!!.sharedState().members.any { it.id == firstId } },
        "added again: M joins with A, and B hears of it ($hf / $gf)")
    b.auto.stop(); b.link?.bye()
    check(eventually { listOf(a, b).all { it.liveAutoLinks().isEmpty() && it.link?.linked != true } }, "added again: A and B are apart, both unlocked")
    check(!m.vaults.leave(memberId) && m.vaults.membership()?.member == firstId, "added again: a late \"removed\" for the membership before does not end the one it has now")
    val leftFirst = m.noLongerShared
    a.vault!!.removeMember(firstId)
    check(eventually(20_000) { !m.vaults.isMember() && m.noLongerShared > leftFirst }, "added again: removed on A, M leaves")
    val (ha, ga, _) = shareWith(a, m)
    a.auto.stop()
    val again = m.vaults.membership()?.member ?: ""
    check(ha is Outcome.SharedWith && ga is Outcome.SharedBy && again != firstId && b.vault!!.sharedState().members.let { ms -> ms.any { it.id == firstId } && ms.none { it.id == again } },
        "added again: M is back under a new id; B still has the old one ($ha / $ga)")
    val (hb, gb, _) = shareWith(b, m, answer = null)
    check(hb == Outcome.Failed("not a member") && gb == Outcome.NotShared && m.vaults.membership()?.member == again,
        "added again: B's share code changes nothing for it ($hb / $gb)")
    val leftBefore = m.noLongerShared
    val reached = b.auto.home(0)!!.strangersForTest
    m.auto.stop(); b.auto.start(); m.auto.start() // A is away: M meets B alone
    check(eventually { b.auto.home(0)!!.strangersForTest > reached }, "added again: M connects to B, which does not know it")
    Thread.sleep(1_000)
    check(m.vaults.membership()?.member == again && m.noLongerShared == leftBefore && m.store.shared != null, "added again: M is not told it was removed, and keeps everything")
    val againUpdated = m.memberUpdated
    a.auto.start()
    check(eventually { b.vault!!.sharedState().members.any { it.id == again } } && eventually(20_000) { m.memberUpdated > againUpdated },
        "added again: once B has synced with A, B knows M, and M is updated")
    b.vault!!.removeMember(again)
    check(eventually(20_000) { !m.vaults.isMember() && m.noLongerShared > leftBefore }, "added again: removed for real, it is told and leaves")

    listOf(a, b, c, m, s).forEach { it.auto.stop() }
    a.lock(); b.lock()
    check(eventually { net.autoAds.isEmpty() }, "auto: in the background nothing advertises")
}

/**
 * "Share anything" (SPEC.md 6.11, decision 22): every kind by id and by its
 * switch, cut down to what a member may have; a shared file's blob over the
 * `share` session. [a] and [b] are unlocked, [m] is a phone member; all of
 * it is undone at the end.
 */
fun shareAnythingTest(net: LocalNet, a: Device, b: Device, m: Device) {
    val v = a.vault!!
    val before = v.sharedState()
    val card = v.addItem("card", "Visa Gold", mapOf("cardholder" to "A Owner", "number" to "4111 1111 1111 1111", "expiry" to "08/29",
        "cvv" to "123", "pin" to "4321"), "card notes stay")
    val passport = v.addItem("identity", "", mapOf("document" to "Passport", "name" to "Alice Smith", "number" to "PA1234567", "issuer" to "New Zealand"), "")
    val wifi = v.addItem("wifi", "", mapOf("ssid" to "Homenet", "password" to "correct horse"), "")
    val ssh = v.addItem("ssh", "buildbox", mapOf("private_key" to "-----BEGIN OPENSSH PRIVATE KEY-----\nb3Blbn\n-----END OPENSSH PRIVATE KEY-----\n",
        "public_key" to "ssh-ed25519 AAAAC3NzaC1 alice@pixel", "passphrase" to "hunter2"), "")
    val alarm = v.addItem("note", "Alarm", emptyMap(), "code 1")
    val leaseBytes = randomBytes(600_000) // three pieces
    val lease = v.addFile("lease", "lease.pdf", "application/pdf", leaseBytes, "")
    val diary = v.addFile("diary", "diary.txt", "text/plain", "private".toByteArray(), "")
    val each = listOf(card, passport, wifi, ssh, alarm, lease)
    val kindOf = shareableKinds(a.entries())
    check(each.map { kindOf[it.id] } == listOf("card", "identity", "wifi", "ssh", "note", "file") && kindOf[diary.id] == "file",
        "any: shareableKinds names the kind of every entry that can be shared")
    check(Sharing.KINDS.map { "${it.kind} ${it.name} ${it.plural}" } == listOf("login Login Logins", "note Secure note Notes", "card Card Cards",
        "identity ID IDs", "wifi Wi-Fi Wi-Fi", "secret Secret key Secret keys", "ssh SSH key SSH keys", "file File Files"), "any: the eight kinds, in the pane's order")

    // ---- entry by entry ----
    check(each.all { v.setShared(a.entry(it.id)!!, true) } && v.sharedIds().containsAll(each.map { it.id }) && diary.id !in v.sharedIds(),
        "any: Share marks a card, an ID, a Wi-Fi network, an SSH key, a note and a file")
    val out = sharedLogins(v.sharedState(), a.entries()).associateBy { it.id }
    check(out[card.id]!!.item!!.fields.keys == setOf("cardholder", "number", "expiry") && out[card.id]!!.notes.isEmpty() && out[card.id]!!.totp == null &&
        out[ssh.id]!!.item!!.fields.keys == setOf("public_key") && out[wifi.id]!!.item!!.fields.keys == setOf("ssid", "password") &&
        out[lease.id]!!.file!!.let { it.blob == lease.file!!.blob && it.key.contentEquals(lease.file!!.key) },
        "any: a card goes without its CVV, PIN and notes, an SSH key as its public key only, a file with its key")
    val member = v.sharedState().members.first { it.id == m.vaults.membership()!!.member }
    check(v.sealShare(member, "Owner A").blobs == listOf(lease.file!!.blob) && v.heldSharedBlobs(member.id) == listOf(lease.file!!.blob),
        "any: sharedBlobs is the shared file's blob, and not the other file's")
    check(v.memberBlob(lease.file!!.blob, member.id) != null && v.memberBlob(diary.file!!.blob, member.id) == null && v.memberBlob("../../x", member.id) == null,
        "any: an owner device gives a member only a blob that is shared now")
    val rowsById = Sharing.view(v.contents.shared, a.entries())
    check(rowsById.rows.first { it.kind == "file" }.line == "1 of 3 shared" && rowsById.rows.first { it.kind == "card" }.line == "1 of 1 shared" &&
        !rowsById.everything && rowsById.canShare(diary.id) && !rowsById.byKind(lease.id) && rowsById.rows.none { it.on },
        "any: the pane counts n of m per kind (${rowsById.rows.map { it.line }})")

    // ---- one member's own choice, then back to the default ----
    val defaultIds = v.sharedIds()
    check(v.setOwnChoice(member.id, true) && v.sharedState().members.first { it.id == member.id }.own &&
        sharedLogins(v.sharedState(member.id), a.entries()).map { it.id }.toSet() == defaultIds,
        "own: Same as everyone else off: the member's own choice starts as a copy of the default")
    val ownMember = v.sharedState().members.first { it.id == member.id }
    check(v.setShared(lease, false, member.id) &&
        sharedLogins(v.sharedState(member.id), a.entries()).map { it.id }.toSet() == defaultIds - lease.id &&
        v.sharedIds() == defaultIds && v.memberBlob(lease.file!!.blob, member.id) == null && v.sealShare(ownMember, "Owner A").blobs.isEmpty(),
        "own: its changes are its own: no lease file for it (${sharedLogins(v.sharedState(member.id), a.entries()).size} of ${defaultIds.size}), the default unchanged")
    check(v.currentSharedDigest(member.id) != sharedDigest(v.sharedState(), a.entries()) &&
        eventually { b.vault!!.sharedState().members.first { it.id == member.id }.ownIds == v.sharedState().members.first { it.id == member.id }.ownIds },
        "own: it has its own digest, and the other owner phone has the same choice")
    check(v.setOwnChoice(member.id, false) && sharedLogins(v.sharedState(member.id), a.entries()).map { it.id }.toSet() == defaultIds &&
        v.memberBlob(lease.file!!.blob, member.id) != null,
        "own: Same as everyone else on again: the default")

    a.sendSteps.clear(); m.shareSteps.clear()
    val (h1, g1, _) = shareWith(a, m, answer = null)
    check(h1 is Outcome.SharedWith && g1 is Outcome.SharedBy, "any: the member scans again ($h1 / $g1)")
    check(m.store.memberBlobs.keys == setOf(lease.file!!.blob) && m.store.blobs.isEmpty(),
        "any: the shared file's blob came over the share session, into member/blobs and not the phone's own blob store")
    check(m.shareSteps.last().let { it.files && it.done == 1 && it.total == 1 } && a.sendSteps.last().let { it.files && it.done == 1 && it.total == 1 },
        "any: both pictures count the files after the logins (${m.shareSteps.lastOrNull()} / ${a.sendSteps.lastOrNull()})")
    fun get(q: String): List<FoundLogin> { m.biometrics(); return m.quick.find(q) }
    val gCard = get("visa gold").singleOrNull()
    check(gCard != null && gCard.shared && gCard.id == card.id && gCard.totp == null && gCard.card?.number?.filter(Char::isDigit) == "4111111111111111" &&
        gCard.card?.holder == "A Owner" && gCard.card?.expiry == "08/29" && gCard.item?.fields.orEmpty().keys.none { it == "cvv" || it == "pin" } &&
        get("card").any { it.id == card.id },
        "any: the member's Get finds the card by its name and by \"card\": holder, number, expiry, no CVV piece, no PIN")
    val gId = get("passport").singleOrNull(); val gWifi = get("homenet").singleOrNull(); val gSsh = get("buildbox").singleOrNull(); val gNote = get("alarm").singleOrNull()
    check(gId?.id == passport.id && gId.item?.fields?.get("number") == "PA1234567" && gWifi?.id == wifi.id && gWifi.item?.fields?.get("password") == "correct horse" &&
        gSsh?.id == ssh.id && gSsh.item?.fields?.keys == setOf("public_key") && gNote?.id == alarm.id && gNote.notes == "code 1" &&
        listOf(gId, gWifi, gSsh, gNote).all { it!!.shared },
        "any: and the ID, the Wi-Fi network (with its password), the SSH key (public key only) and the note, each with its id")
    check(get("wifi").any { it.id == wifi.id } && get("ssh").any { it.id == ssh.id } && get("id").any { it.id == passport.id },
        "any: the other items are found by their kind's word too")
    val gFile = get("lease").singleOrNull()
    check(gFile != null && gFile.shared && gFile.id == lease.id && gFile.file == "lease.pdf" && gFile.fileRef?.blob == lease.file!!.blob &&
        m.quick.hasSharedFile(gFile.fileRef!!) && m.quick.openSharedFile(gFile.fileRef!!)?.contentEquals(leaseBytes) == true,
        "any: Get finds the shared file by its label and opens it to the same bytes, with no unlock")
    check(get("diary").isEmpty(), "any: the file that is not shared is not found")
    m.biometrics()
    val withMe = m.quick.sharedSites(notes = true)!!
    check(withMe.containsAll(listOf("Alarm", "Visa Gold", "Homenet", "buildbox", "lease")) && withMe.last() == "lease" && "diary" !in withMe,
        "any: with me lists the sites, then the notes, the other items and the files by name ($withMe)")

    // ---- on the wire: a member written from the document asks for blobs ----
    val doc = DocMember("Doc Files")
    a.qrs.clear(); a.asked.clear()
    val hDoc = a.hostShare()
    val qrDoc = a.qrs.next()
    val ok = thread { a.asked.next(); a.engine.answerShare(true) }
    val asks = listOf(diary.file!!.blob, lease.file!!.blob, "../../x", "0".repeat(64))
    check(doc.scan(net.advertised.getValue("Owner A"), qrDoc, want = asks) == "share_package" && hDoc.next() is Outcome.SharedWith,
        "any: a phone written from the document joins and asks for four blobs")
    ok.join()
    check(doc.blobs == listOf(lease.file!!.blob), "any: share_package carries blobs: the shared file's id, in the clear")
    check(doc.answers.keys.toList() == asks && doc.answers[lease.file!!.blob]?.let { fileBlobId(it) == lease.file!!.blob } == true &&
        doc.answers[diary.file!!.blob] == null && doc.answers["../../x"] == null && doc.answers["0".repeat(64)] == null,
        "any: answered in the order asked: the shared blob whole, blob_none for one that is not shared, not a blob id or not held")
    val docFile = doc.logins.single { it.file != null }
    check(docFile.quick && openFile(docFile.file!!, doc.answers[lease.file!!.blob]!!).contentEquals(leaseBytes) &&
        doc.logins.none { it.item?.fields?.keys.orEmpty().any { k -> k in setOf("cvv", "pin", "private_key", "passphrase") } },
        "any: the package's file opens that blob; no item in it has a CVV, PIN or private key")
    v.removeMember(v.sharedState().members.first { it.name == "Doc Files" }.id)

    // ---- Leave removes every blob ----
    val f = Device("Pixel F", net)
    val (hf, gf, _) = shareWith(a, f)
    check(hf is Outcome.SharedWith && gf is Outcome.SharedBy && f.store.memberBlobs.keys == setOf(lease.file!!.blob), "any: a new phone gets the file with the rest ($hf / $gf)")
    f.vaults.leave()
    check(f.store.memberBlobs.isEmpty() && !f.vaults.isMember(), "any: Leave deletes every shared file's blob")
    v.removeMember(v.sharedState().members.first { it.name == "Pixel F" }.id)

    // ---- a whole kind, and Everything ----
    each.forEach { v.setShared(a.entry(it.id)!!, false) }
    check(each.none { it.id in v.sharedIds() }, "any: Stop sharing each: none of them is shared")
    check(v.setShared(a.entry(alarm.id)!!, true), "any: the note alone, chosen one by one")
    check(listOf("card", "identity", "wifi", "ssh", "file").all { v.setShareKind(it, true) } && !v.setShareKind("file", true) &&
        v.sharedIds().containsAll(listOf(card.id, passport.id, wifi.id, ssh.id, lease.id, diary.id)) && v.sharedState().ids.let { alarm.id in it && card.id !in it },
        "any: a kind's switch shares every entry of the kind, the other file too, and leaves ids alone")
    val later = v.addItem("wifi", "", mapOf("ssid" to "Cabin", "password" to "pw"), "")
    val view = Sharing.view(v.contents.shared, a.entries())
    check(later.id in v.sharedIds() && view.byKind(later.id) && !view.byKind(alarm.id) && view.rows.first { it.kind == "wifi" }.let { it.on && it.line == "2 of 2 shared" } &&
        view.rows.first { it.kind == "file" }.line == "3 of 3 shared" && !view.everything,
        "any: an entry added later is shared by its kind's switch (${view.rows.map { it.line }})")
    check(eventually { b.vault!!.sharedIds() == v.sharedIds() && b.vault!!.sharedState().kinds.toSet() == v.sharedState().kinds.toSet() },
        "any: the kind switches sync to the other owner phone")
    check(v.setShareEverything(true) && Sharing.everything(v.sharedState()) && v.sharedState().all && v.sharedState().kinds.toSet() == Sharing.WHOLE.toSet() &&
        !v.setShareEverything(true), "any: Everything turns Logins and the six kinds on")
    check(v.setShareKind("note", false) && !Sharing.everything(v.sharedState()) && alarm.id in v.sharedIds(),
        "any: one kind off: Everything is off, and the note chosen one by one is still shared")
    check(v.setShareEverything(false) && !v.sharedState().all && v.sharedState().kinds.isEmpty() &&
        v.sharedIds() == before.let { s -> sharedLogins(s, a.entries()).map { it.id }.toSet() } + alarm.id,
        "any: Everything off: back to what was chosen one by one")

    // ---- un-sharing a file: the member's blob goes with its next accepted package ----
    check(m.store.memberBlobs.size == 1, "any: the member still holds the blob until then")
    val (h2, g2, _) = shareWith(a, m, answer = null)
    check(h2 is Outcome.SharedWith && g2 is Outcome.SharedBy && m.store.memberBlobs.isEmpty() && get("lease").isEmpty() && get("visa gold").isEmpty() &&
        get("alarm").size == 1, "any: the next package leaves the file out; the member deletes its blob and finds only what is still shared")
    v.setShared(a.entry(alarm.id)!!, false)
    (each + diary + later).forEach { v.delete(a.entry(it.id)!!) }
    check(v.sharedIds() == sharedLogins(before, a.entries()).map { it.id }.toSet(), "any: all undone: shared as before")
    shareWith(a, m, answer = null)
}

/** The 2FA codes sent with an Allow: each good in its own period, for five minutes and no longer, and nothing malformed taken. */
private fun codesAheadTest(totp: Totp) {
    val t0 = 1_800_000_007L
    val ahead = CodesAhead.of(totp, t0)!!
    fun at(sec: Long) = ahead.at(t0 + sec)
    check((0L..CODES_AHEAD_SEC).all { s -> at(s)?.let { it.code == totpCode(totp, (t0 + s).toULong()).code && it.left in 1..it.period } == true },
        "codes ahead: at each second of the five minutes, the code of that second")
    check(at(0)!!.next == totpCode(totp, ahead.untilSec.toULong()).code && at(CODES_AHEAD_SEC + ahead.period) == null &&
        ahead.at(ahead.untilSec + (ahead.codes.size - 1) * ahead.period - 1)!!.next.isEmpty(), "codes ahead: each with the next one, and none after the last")
    val wire = mapOf("t" to "login_grant", "now" to t0, "codes" to listOf(ahead.json("x"), ahead.json("other"), mapOf("id" to "y", "until" to 1, "period" to 30, "codes" to listOf("12a456"))))
    check(CodesAhead.read(wire, setOf("x", "y"), t0) == mapOf("x" to ahead) && CodesAhead.read(wire - "codes", setOf("x"), t0).isEmpty(),
        "codes ahead: read back for the grant's own logins, and a malformed one is dropped")
    // A bot whose clock is wrong, and the message sent again 100 s after the Allow: still the code of that second.
    val kept = wire - "now"
    check(listOf(-86_400L, -90L, -20L, 20L, 90L, 86_400L).all { off ->
        listOf(0L, 100L).all { sent ->
            val got = CodesAhead.read(CodesAhead.sentAt(kept, t0 + sent), setOf("x"), t0 + sent + off).getValue("x")
            (sent..CODES_AHEAD_SEC).all { s -> got.at(t0 + s + off)?.code == totpCode(totp, (t0 + s).toULong()).code } &&
                got.at(t0 + CODES_AHEAD_SEC + ahead.period + off) == null
        }
    }, "codes ahead: a bot with a wrong clock gives the code good now by the owner's, and none after the last")
    check(CodesAhead.sentAt(kept - "codes", t0) == kept - "codes", "codes ahead: a grant without codes says no time")
}

/** What a locked device keeps of the shared logins with a code, and which one an ask is for (SPEC.md 6.30). */
private fun askedLoginTest() {
    fun hashes(vararg l: Pair<String, String>) = codeLoginHashes(l.toList()).toSet()
    check(hashes("accounts.site.example" to "u") == setOf(codeLoginHash("accounts.site.example", "u"), codeLoginHash("*.site.example", "u")) &&
        hashes("accounts.site.example" to "u", "admin.site.example" to "u").size == 2 && hashes("site.example" to "u", "admin.site.example" to "u").size == 2 &&
        hashes("accounts.site.example" to "u", "admin.site.example" to "v").size == 4,
        "ask, subdomains: a locked device knows a login by its site alone only when it is the site's only one of that username")
    fun asked(host: String, vararg l: String) = codeLoginAsked(l.toList(), host, "u") { it to "u" }
    check(asked("https://Admin.site.example/x", "accounts.site.example", "admin.site.example") == "admin.site.example" &&
        asked("site.example", "accounts.site.example", "admin.site.example") == null && asked("site.example", "accounts.site.example") == "accounts.site.example" &&
        asked("bob.github.io", "alice.github.io") == null && asked("accounts.site.example", "admin.site.example") == null &&
        codeLoginAsked(listOf("site.example"), "site.example", "v") { it to "u" } == null,
        "ask, subdomains: an ask is for its own host's login, never another subdomain's")
}

/**
 * A bot's ask for the code of a login saved on a subdomain (SPEC.md 6.30),
 * with the same username on another subdomain of the site, and one on a third
 * not shared: shown on the unlocked owner phones [a] and [b] and the locked
 * [c], answered with that login's own code, unlocked and locked. Returns the
 * logins it added.
 */
private fun subdomainAsksTest(a: Device, b: Device, c: Device, bot: Device, botId: String, totp: Totp): List<Entry> {
    askedLoginTest()
    val second = parseOtpauth("otpauth://totp/Sub:u?secret=GEZDGNBVGY3TQOJQ&issuer=Sub")
    val accounts = a.vault!!.add("accounts.subs.example", "bot", "4ccounts", "", totp = totp)
    val admin = a.vault!!.add("admin.subs.example", "bot", "4dmin", "", totp = second)
    val private = a.vault!!.add("private.subs.example", "bot", "pr1vate", "", totp = second)
    listOf(accounts, admin).forEach { a.vault!!.setShared(a.entry(it.id)!!, true) }
    check(eventually { listOf(a, b).all { d -> d.vault!!.sharedCodeLogins(botId).map { it.first }.containsAll(listOf(accounts.host, admin.host)) } } &&
        eventually { c.vaults.codeLoginKnown(accounts.host, "bot") && c.vaults.codeLoginKnown(admin.host, "bot") },
        "ask, subdomains: two logins of one site and username, shared; the locked phone knows both")
    check(!c.vaults.codeLoginKnown("subs.example", "bot") && !c.vaults.codeLoginKnown(private.host, "bot"),
        "ask, subdomains: and neither the site alone, which could be either, nor the one not shared")

    fun codes(t: Totp) = nowSeconds().let { n -> (n - 2..n + 1).map { totpCode(t, it.toULong()).code } }
    listOf(admin to second, accounts to totp).forEach { (e, t) ->
        listOf(a, b, c).forEach { it.codeAsks.clear() }
        val ask = bot.auto.askCode(e.host, "bot", "Auto Bot")!!
        check(eventually { listOf(a, b, c).all { d -> d.codeAsks.any { it.id == ask && it.host == e.host } } }, "ask, subdomains: every owner phone, locked or not, asks about ${e.host}")
        val held = a.auto.memberAsks().first { it.id == ask }
        check(a.auto.giveCodeOf(ask, a.vault!!.codeAsked(held.host, held.username)!!) != null && eventually { bot.auto.myAsk(ask)?.state == MyAsk.State.GIVEN } &&
            bot.auto.myAsk(ask)!!.code in codes(t), "ask, subdomains: Send code, unlocked, gives ${e.host}'s own code")
    }
    val stray = bot.auto.askCode(private.host, "bot", "Auto Bot")!!
    Thread.sleep(1_500)
    check(listOf(a, b, c).none { d -> d.codeAsks.any { it.id == stray } }, "ask, subdomains: a share of the others does not cover one that is not shared")

    // Locked: each phone's own piece of the login asked for.
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault); a.biometrics(); a.quick.rebuildIfApproved()
    listOf(admin to second, accounts to totp).forEach { (e, t) ->
        a.biometrics(); c.biometrics()
        val piece = a.quick.codeForAsk(e.host, "bot")
        check(piece != null && piece.piece.toInt() != 0 && c.quick.codeForAsk(e.host, "bot", piece)?.let { totpCode(it, 59uL).code } == totpCode(t, 59uL).code,
            "ask, subdomains: Send code, locked, joins the two pieces of ${e.host}'s own code")
    }
    a.biometrics()
    check(a.quick.codeForAsk("subs.example", "bot") == null, "ask, subdomains: locked, the site alone gives none of them")
    return listOf(accounts, admin, private)
}

/**
 * Ask first (SPEC.md 6.33; APP-PROTOCOL.md "A member asking for logins"): a
 * bot joins with `"agent":true` and starts on Ask first; its package has its
 * ask-first logins without passwords, an Always available one whole; an ask
 * reaches the unlocked owner phones (never the locked one); Allow, Decline,
 * End access, a grant running out, a newer ask replacing one, a change
 * grant answering code asks with no prompt, 10 asks an hour; a phone member
 * is unaffected. [a] and [b] are unlocked, [c] locked, [m] a phone member.
 */
fun askFirstTest(net: LocalNet, a: Device, b: Device, c: Device, m: Device, totp: Totp) {
    codesAheadTest(totp)
    val bank = a.vault!!.add("bank.example", "bot", "b4nk", "PIN in the safe", totp = totp)
    val mail = a.vault!!.add("mail.example", "bot", "b4nk", "")
    val always = a.vault!!.add("always.example", "bot", "4lw4ys-there-long-enough", "")
    listOf(bank, mail, always).forEach { a.vault!!.setShared(a.entry(it.id)!!, true) }

    // Its clock is 90 s slow for the codes that come with a grant.
    val slow = EngineConfig(helloTimeoutMs = fast.helloTimeoutMs, codesClock = { nowSeconds() - 90 }, pingMs = fast.pingMs, deadMs = fast.deadMs,
        bindAddress = fast.bindAddress, autoYieldMs = fast.autoYieldMs, autoRetryMs = fast.autoRetryMs, tailcat = false)
    val bot = Device("Auto Bot", net, windowMs = 14_000, config = slow)
    bot.auto.openGrant = { sealed -> bot.key.authenticate(); openLoginGrant(bot.key, bot.key.publicKey, sealed) }
    a.qrs.clear(); a.asked.clear()
    val h = a.hostShare()
    val qr = a.qrs.next()
    val g = bot.async { it.joinShare(readScan(qr).qr, "", agent = true) }
    check(a.asked.poll(10, TimeUnit.SECONDS) == "Auto Bot", "ask first: the owner is asked \"Share with Auto Bot?\"")
    a.engine.answerShare(true)
    val (hb, gb) = h.next() to g.next()
    check(hb is Outcome.SharedWith && gb is Outcome.SharedBy, "ask first: the bot joins ($hb / $gb)")
    val botId = bot.vaults.membership()!!.member
    val mId = m.vaults.membership()!!.member
    val members = a.vault!!.sharedState().members
    check(members.first { it.id == botId }.let { it.agent && it.ask } && members.first { it.id == mId }.let { !it.agent && !it.ask },
        "ask first: share_hello's \"agent\":true makes a bot on Ask first; the phone member stays as it was")
    bot.biometrics()
    val first = bot.quick.sharedPackageOpened()!!
    val asked = first.askFirst.associateBy { it.id }
    check(listOf(bank.id, mail.id, always.id).all { it in asked } && first.logins.none { it.id in asked } && run { bot.biometrics(); bot.quick.lookup("bank.example").isEmpty() },
        "ask first: the bot's package has its logins as ask first, none of them in its logins or its quick store")
    check(asked.getValue(bank.id).let { it.host == "bank.example" && it.username == "bot" && it.ownerCode && it.health?.why?.contains("reused") == true &&
        it.health?.group == asked.getValue(mail.id).health?.group && (it.health?.group ?: 0u) > 0u },
        "ask first: each with site, username, its code kept by the owner, and a health line (reused, one group for the two) (${asked[bank.id]?.health})")

    // Always available stays whole: a new package, with no scan.
    check(a.vault!!.setAlwaysAvailable(botId, always.id, true), "ask first: Always available for one login")
    bot.auto.start()
    check(eventually { bot.store.waitingShare != null }, "ask first: the change reaches the bot as a new package")
    settled { bot.store.waitingShare }
    bot.biometrics()
    bot.quick.useWaiting()
    bot.biometrics()
    val second = bot.quick.sharedPackageOpened()!!
    check(second.logins.any { it.id == always.id && it.password == always.password } && second.askFirst.none { it.id == always.id } &&
        second.askFirst.any { it.id == bank.id }, "ask first: the Always available login comes whole, the others stay ask first")
    // A phone member gets everything whole, as before.
    check(eventually { m.store.waitingShare != null || run { m.biometrics(); m.quick.lookup("bank.example").isNotEmpty() } }, "ask first: M gets the new logins")
    settled { m.store.waitingShare }
    m.biometrics()
    check(m.quick.lookup("bank.example").map { it.password } == listOf("b4nk"), "ask first: a phone member gets the password, as before")

    // ---- an ask; Allow on A ----
    val ask1 = bot.auto.askLogins(listOf(bank.id, mail.id, "not-a-login"), "use", "Pay the\nelectricity bill", "Auto Bot")!!
    check(eventually { listOf(a, b).all { d -> d.auto.loginAsks().any { it.id == ask1 } } }, "ask first: both unlocked owner phones take the ask")
    val shown = a.auto.loginAsks().first { it.id == ask1 }
    check(shown.member == "Auto Bot" && shown.memberId == botId && shown.purpose == "use" && shown.reason == "Pay the electricity bill" &&
        shown.logins.map { it.id } == listOf(bank.id, mail.id), "ask first: with the bot's name, its reason, and only its ask-first logins")
    check(LoginAskWords.rowDetail(shown.logins.first()) == "bot · 2FA" && LoginAskWords.rowDetail(shown.logins.last()) == "bot" &&
        LoginAskWords.codesLine(shown, setOf(bank.id)) == "Includes 2FA codes for the next 5 minutes." && LoginAskWords.codesLine(shown, setOf(mail.id)) == null &&
        LoginAskWords.codesLine(shown.copy(purpose = "change"), setOf(bank.id)) == "Includes 2FA codes for the next 8 hours.",
        "ask first: the prompt says which login has a 2FA code, and for how long Allow covers it")
    listOf(a, b).forEach { it.codeAsks.clear() }
    check(a.auto.allowLogins(ask1, listOf(bank.id), 1_440) != null, "ask first: A allows one of the two for 1 day")
    check(eventually { bot.auto.myLoginAsk(ask1)?.state == MyLoginAsk.State.ALLOWED }, "ask first: the bot gets the grant")
    check(bot.auto.grantedLogin(bank.id)?.let { it.password == "b4nk" && it.notes == "PIN in the safe" } == true && bot.auto.grantedLogin(mail.id) == null &&
        bot.auto.myLoginAsk(ask1)!!.allowed == listOf(bank.id), "ask first: the password and notes of the login allowed, not the other")
    check(eventually { ask1 in b.loginAskDone && b.auto.loginGrants().any { it.id == ask1 && it.ids == listOf(bank.id) && it.member == "Auto Bot" } },
        "ask first: B drops the ask and shows the grant running (login_ask_done)")
    check(eventually { a.vault!!.contents.activity.any { it.kind == "login_allowed" && it.name == "Auto Bot" && it.count == 1u && it.site == "1440" } } &&
        a.vault!!.contents.activity.any { it.kind == "login_ask" && it.name == "Auto Bot" && it.count == 2u },
        "ask first: A's activity log has the ask and the Allow")
    check(activityText(a.vault!!.contents.activity.first { it.kind == "login_allowed" }) == "1 login allowed for Auto Bot for 1 day" &&
        activityText(a.vault!!.contents.activity.first { it.kind == "login_ask" }) == "Auto Bot asked for 2 logins",
        "ask first: as the activity log says it")
    // The 2FA code came with the Allow (SPEC.md 6.33): the one good now, for five minutes, and no prompt.
    check(eventually { bot.auto.grantedCode(bank.id) != null } && nowSeconds().let { t -> bot.auto.grantedCode(bank.id)!!.code in listOf(t - 1, t, t + 1).map { totpCode(totp, it.toULong()).code } },
        "ask first: the login's 2FA code comes with the Allow, the one good now, though the bot's clock is 90 s slow")
    check(bot.auto.grantedCode(mail.id) == null && listOf(a, b).all { it.codeAsks.isEmpty() }, "ask first: none for the other login, and no second prompt")
    check(a.vault!!.contents.activity.any { it.kind == "code_given" && it.site == "bank.example" && it.name == "Auto Bot" }, "ask first: A's activity log says a code was sent")
    // Later than that the owner is asked, though the grant still runs.
    val later = bot.auto.askCode("bank.example", "bot", "Auto Bot")!!
    check(eventually { listOf(a, b).all { d -> d.codeAsks.any { it.id == later } } }, "ask first: a code ask under a grant to use still asks the owner")
    check(a.auto.declineAsk(later) && eventually { bot.auto.myAsk(later)?.state == MyAsk.State.DECLINED }, "ask first: who declines it")
    bot.auto.noteLoginUsed(bank.id)
    bot.auto.noteLoginUsed(mail.id) // not granted: not counted
    check(eventually { listOf(a, b).any { d -> d.vault!!.contents.activity.any { it.kind == "login_used" && it.site == "bank.example" && it.name == "Auto Bot" } } },
        "ask first: a Get of an allowed login reaches the owner's activity log")
    check(listOf(a, b).none { d -> d.vault!!.contents.activity.any { it.kind == "login_used" && it.site == "mail.example" } }, "ask first: a login not allowed is never reported")

    // ---- End access on B ----
    check(b.auto.endLoginAccess(ask1), "ask first: End access on B")
    check(eventually { bot.auto.grantedLogin(bank.id) == null && bot.auto.myLoginAsk(ask1)?.state == MyLoginAsk.State.ENDED },
        "ask first: the bot drops the grant")
    check(bot.auto.grantedCode(bank.id) == null, "ask first: and its 2FA codes")
    check(eventually { a.auto.loginGrants().none { it.id == ask1 } } && eventually { b.vault!!.contents.activity.any { it.kind == "login_ended" && it.name == "Auto Bot" } },
        "ask first: A no longer shows it running; B's activity log says access ended")

    // ---- Decline on B ----
    val ask2 = bot.auto.askLogins(listOf(mail.id), "use", "Read the mail", "Auto Bot")!!
    check(eventually { listOf(a, b).all { d -> d.auto.loginAsks().any { it.id == ask2 } } } && b.auto.declineLoginAsk(ask2), "ask first: B declines the next ask")
    check(eventually { bot.auto.myLoginAsk(ask2)?.state == MyLoginAsk.State.DECLINED } && bot.auto.grantedLogin(mail.id) == null, "ask first: the bot hears it declined")
    check(eventually { ask2 in a.loginAskDone && a.auto.loginAsks().none { it.id == ask2 } }, "ask first: and A drops it")

    // ---- a grant runs out ----
    val ask3 = bot.auto.askLogins(listOf(mail.id), "use", "Once more", "Auto Bot")!!
    // The owner saves the grant before it sends it, over a second on a busy machine: one of 2 seconds could be over when it came.
    var ends = 0L
    check(eventually { a.auto.loginAsks().any { it.id == ask3 } } && run { ends = nowSeconds() + 6; a.auto.allowLoginsUntil(ask3, listOf(mail.id), ends, 1_440) } != null,
        "ask first: A allows a grant that ends in 6 seconds")
    check(eventually { bot.auto.grantedLogin(mail.id)?.password == "b4nk" }, "ask first: the bot holds it")
    Thread.sleep(maxOf(0, ends * 1_000 - System.currentTimeMillis()) + 1_100)
    check(bot.auto.grantedLogin(mail.id) == null && a.auto.loginGrants().none { it.id == ask3 } && eventually { b.auto.loginGrants().none { it.id == ask3 } },
        "ask first: at its end the bot no longer has it, and no owner phone shows it running")

    // ---- a newer ask replaces one; a change grant answers code asks with no prompt ----
    val ask4 = bot.auto.askLogins(listOf(bank.id), "change", "Rotate", "Auto Bot")!!
    check(eventually { a.auto.loginAsks().any { it.id == ask4 } }, "ask first: an ask to change")
    val ask5 = bot.auto.askLogins(listOf(bank.id), "change", "Rotate it now", "Auto Bot")!!
    check(eventually { a.auto.loginAsks().map { it.id } == listOf(ask5) && ask4 in a.loginAskDone } && bot.auto.myLoginAsk(ask4)?.state == MyLoginAsk.State.ENDED,
        "ask first: a newer ask replaces it (one open per bot)")
    check(a.auto.allowLogins(ask5, listOf(bank.id), 525_600) != null && eventually { bot.auto.grantedLogin(bank.id) != null }, "ask first: A allows the change")
    check(eventually { b.auto.loginGrants().any { it.id == ask5 && it.purpose == "change" } }, "ask first: B knows it is a change grant")
    listOf(a, b).forEach { it.codeAsks.clear() }
    val codeAsk = bot.auto.askCode("bank.example", "bot", "Auto Bot")!!
    check(eventually { bot.auto.myAsk(codeAsk)?.state == MyAsk.State.GIVEN } && bot.auto.myAsk(codeAsk)!!.current()?.first.let { c ->
        c == totpCode(totp, nowSeconds().toULong()).code || c == totpCode(totp, (nowSeconds() - 1).toULong()).code },
        "ask first: while the change grant runs, the bot's code ask is answered at once")
    // Both phones may take the ask at the same moment: the one that answers second has nothing to ask either.
    Thread.sleep(1_000)
    check(listOf(a, b).none { d -> d.codeAsks.any { it.id == codeAsk } }, "ask first: with no prompt on either owner phone")
    bot.auto.keepGrantsFor(setOf(mail.id))
    check(bot.auto.grantedLogin(bank.id) == null, "ask first: a package in which the login is no longer ask first drops its grant")
    // The owner's app restarted: nothing in memory, the grant is in the vault.
    val fresh = AutoSync(a.identity, a.vaults, net.syncAdvertiser(), net.syncBrowser("A again"), "A again", object : AutoSyncListener {})
    fresh.setUnlocked(a.vault!!)
    check(eventually { fresh.loginGrants().any { it.id == ask5 && it.memberId == botId && it.ids == listOf(bank.id) && it.purpose == "change" && it.untilSec > nowSeconds() + 364 * 86_400L } },
        "ask first: after a restart A still shows the grant, a year long")
    check(a.auto.endLoginAccess(ask5), "ask first: A ends it")
    check(eventually { fresh.loginGrants().none { it.id == ask5 } } && a.vault!!.sharedState().members.first { it.id == botId }.grants.first { it.id == ask5 }.ended,
        "ask first: and the vault says it ended")
    fresh.setUnlocked(null)

    // ---- 10 an hour ----
    val more = (6..10).map { i ->
        val id = bot.auto.askLogins(listOf(mail.id), "use", "Ask $i", "Auto Bot")!!
        check(eventually { a.auto.loginAsks().any { it.id == id } }, "ask first: ask $i of the hour reaches A")
        if (i == 10) {
            // Locked with the ask open, then the decoy: nothing of the real vault's shows there. The real vault again: it does.
            a.lock(); b.lock()
            check(a.auto.loginAsks().isEmpty(), "ask first: locked, no ask is listed")
            val said = a.loginAskList.size
            check(unlockBoth(a, b, "not home") && a.vault!!.isDecoy && eventually { a.vault!!.ready }, "ask first: the decoy opens")
            Thread.sleep(2_000)
            check(a.auto.loginAsks().isEmpty() && a.loginAskList.size == said, "ask first: the real vault's ask is not listed in the decoy, nor said there")
            a.lock(); b.lock()
            check(unlockBoth(a, b, "auto") && !a.vault!!.isDecoy && eventually { a.vault!!.ready && a.auto.loginAsks().any { it.id == id } }, "ask first: the real vault again: its ask is back")
        }
        a.auto.declineLoginAsk(id)
        check(eventually { bot.auto.myLoginAsk(id)?.state == MyLoginAsk.State.DECLINED }, "ask first: and is declined")
        id
    }
    check(more.size == 5 && throws<ProtocolException> { bot.auto.askLogins(listOf(mail.id), "use", "Ask 11", "Auto Bot") },
        "ask first: the 11th ask of the hour is refused")

    // ---- a locked owner phone never says who asks; a phone member's ask is never taken ----
    check(c.loginAskList.isEmpty() && c.auto.loginAsks().isEmpty(), "ask first: the locked phone never said who asks, nor for what")
    val fromM = m.auto.askLogins(listOf(bank.id), "use", "Me too", "")!!
    Thread.sleep(1_000)
    check(c.auto.lockedLoginAsks().none { it.id == fromM }, "ask first: nor by a locked phone")
    check(listOf(a, b).none { d -> d.auto.loginAsks().any { it.id == fromM } }, "ask first: a phone member (not a bot) is never asked about")

    val subs = subdomainAsksTest(a, b, c, bot, botId, totp)

    bot.auto.stop()
    a.vault!!.removeMember(botId)
    subs.forEach { a.vault!!.delete(a.entry(it.id)!!) }
    lockedAsksTest(net, a, b, c, bank, mail)
    listOf(bank, mail, always).forEach { e -> a.entry(e.id)?.let { a.vault!!.delete(it) } }
}

/**
 * A bot asks while every owner phone is locked (SPEC.md 6.33): a locked phone
 * says only that there is an ask, opens it under one user check from what the
 * unlocked vault left there, and answers it. [a] and [b] unlocked at the
 * start and at the end, [c] locked throughout: it has its share from a sync.
 */
fun lockedAsksTest(net: LocalNet, a: Device, b: Device, c: Device, bank: Entry, mail: Entry) {
    val key = a.vault!!.addItem("secret", "Locked key", mapOf("secret" to "sk-locked", "type" to "API key"), "")
    a.vault!!.setShared(key, true)
    val beforeBot = c.vaults.mainRoster()!!
    val bot = Device("Night Bot", net, windowMs = 14_000)
    bot.auto.openGrant = { sealed -> bot.key.authenticate(); openLoginGrant(bot.key, bot.key.publicKey, sealed) }
    a.qrs.clear(); a.asked.clear()
    val h = a.hostShare()
    val qr = a.qrs.next()
    val g = bot.async { it.joinShare(readScan(qr).qr, "", agent = true) }
    a.asked.poll(10, TimeUnit.SECONDS)
    a.engine.answerShare(true)
    check(h.next() is Outcome.SharedWith && g.next() is Outcome.SharedBy, "locked asks: a bot joins")
    val botId = bot.vaults.membership()!!.member
    fun opened(d: Device): List<LockedBot> { d.biometrics(); return d.quick.lockedBots() }
    check(eventually { a.store.lockedBots != null && opened(a).any { it.id == botId } }, "locked asks: the unlocked phone keeps what the bot may ask for, sealed to itself")
    // (And that it is a member. C takes both phones' lists, and one of B's from before the bot can still be on its way: it settles first.)
    fun ready(d: Device) = d.store.lockedBots != null && opened(d).any { it.id == botId } && d.vaults.mainRoster()?.members?.any { it.id == botId } == true
    check(eventually(20_000) { ready(b) && ready(c) && run { Thread.sleep(1_500); ready(c) } }, "locked asks: and gives a locked phone the same, sealed to that phone")
    opened(c).first { it.id == botId }.let { k ->
        check(k.name == "Night Bot" && k.logins.map { it.id }.toSet().containsAll(listOf(bank.id, mail.id)) && k.logins.none { it.id == key.id },
            "locked asks: with its name and its quick access logins, never a secret key")
    }
    // Another phone that has not heard of the bot yet: its list is older, and drops nobody.
    fun hears(r: MainRoster) = c.vaults.keepMembers(c.store.main!!, r.members, r.membersGone, heard = true)
    fun knows() = c.vaults.mainRoster()!!.members.any { it.id == botId }
    hears(beforeBot)
    check(knows(), "locked asks: an older list of members, from another phone, does not drop the bot")
    val withBot = c.vaults.mainRoster()!!
    check(throws<NotApprovedException> { a.quick.lockedBots() }, "locked asks: never opened without a user check")
    val clear = listOf(a, c).flatMap { listOf(it.store.lockedBots!!, it.store.mainRoster!!) }.map { String(it, Charsets.ISO_8859_1) }
    check(clear.none { "b4nk" in it || "bank.example" in it || "Night Bot" in it }, "locked asks: neither the passwords, the sites nor the bot's name is in the clear")

    a.lock(); b.lock()
    bot.auto.start()
    val said = listOf(a, b, c).sumOf { it.loginAskList.size }
    val ask1 = bot.auto.askLogins(listOf(bank.id, mail.id, key.id), "use", "Pay the bill", "Night Bot")!!
    check(eventually(20_000) { listOf(a, b, c).all { d -> d.auto.lockedLoginAsks().any { it.id == ask1 } } }, "locked asks: every locked phone has the ask")
    check(!bot.auto.ownerUnlockedNow() && listOf(a, b, c).sumOf { it.loginAskList.size } == said && listOf(a, b, c).all { it.auto.loginAsks().isEmpty() },
        "locked asks: the bot is told nothing of it, and no phone says who asks")
    val held = c.auto.lockedLoginAsks().single()
    val bots = opened(c)
    val shown = held.reviewed(bots)!!
    check(shown.member == "Night Bot" && shown.reason == "Pay the bill" && shown.logins.map { it.host } == listOf("bank.example", "mail.example") && held.needUnlock(bots) == 1,
        "locked asks: after the check, the bot, its reason and the logins, and that one more needs an unlock")
    check(LoginAskWords.codesLine(shown, setOf(bank.id)) == null, "locked asks: no 2FA code is promised")
    check(c.auto.allowLockedLogins(ask1, bots.map { it.copy(key = randomKey()) }, listOf(bank.id), 1_440) == null, "locked asks: never sealed to a key that is not the member's")
    check(c.auto.allowLockedLogins(ask1, bots, listOf(bank.id, key.id), 1_440)?.ids == listOf(bank.id), "locked asks: C, locked, allows one login")
    check(eventually { bot.auto.grantedLogin(bank.id)?.let { it.password == "b4nk" && it.notes == "PIN in the safe" } == true } && bot.auto.grantedLogin(mail.id) == null && bot.auto.grantedLogin(key.id) == null,
        "locked asks: the bot has that login's password and notes at once, and nothing else")
    check(bot.auto.grantedCode(bank.id) == null, "locked asks: and no 2FA code")
    check(eventually { listOf(a, b, c).all { it.auto.lockedLoginAsks().isEmpty() } }, "locked asks: the ask leaves every phone")
    check(c.store.lockedGrants != null && "b4nk" !in String(c.store.lockedGrants!!), "locked asks: C keeps the grant for its next unlock, with no password")

    val ask2 = bot.auto.askLogins(listOf(mail.id), "use", "Read the mail", "Night Bot")!!
    check(eventually(20_000) { a.auto.lockedLoginAsks().any { it.id == ask2 } } && a.auto.declineLockedAsk(ask2) &&
        eventually { bot.auto.myLoginAsk(ask2)?.state == MyLoginAsk.State.DECLINED }, "locked asks: declined while locked")

    // Taken while locked, then the decoy opens: nothing of it there. Then the vault: its own prompt has it.
    val ask3 = bot.auto.askLogins(listOf(mail.id), "use", "Read it now", "Night Bot")!!
    check(eventually(20_000) { a.auto.lockedLoginAsks().any { it.id == ask3 } }, "locked asks: another ask waits on a locked phone")
    check(unlockBoth(a, b, "not home") && a.vault!!.isDecoy && eventually { a.vault!!.ready }, "locked asks: the decoy opens")
    Thread.sleep(1_500)
    check(a.auto.lockedLoginAsks().isEmpty() && a.auto.loginAsks().isEmpty(), "locked asks: which shows no ask")
    val before = a.store.lockedBots
    check(before != null, "locked asks: and leaves what the vault keeps for its bots")
    a.lock(); b.lock()
    // Allowed here while locked, then unlocked: the grant is in the vault's own record.
    check(eventually(20_000) { a.auto.lockedLoginAsks().any { it.id == ask3 } }, "locked asks: locked again, it waits again")
    check(a.auto.allowLockedLogins(ask3, opened(a), listOf(mail.id), 10_080) != null && eventually { bot.auto.grantedLogin(mail.id)?.password == "b4nk" }, "locked asks: A, locked, allows it for a week")
    check(unlockBoth(a, b, "auto") && !a.vault!!.isDecoy && eventually { a.vault!!.ready }, "locked asks: the vault opens")
    check(eventually { a.vault!!.sharedState().members.first { it.id == botId }.grants.any { it.id == ask3 && !it.ended && it.ids == listOf(mail.id) } && a.store.lockedGrants == null },
        "locked asks: the grant is in the vault's sharing record from then on")
    check(eventually { a.vault!!.contents.activity.any { it.kind == "login_allowed" && it.name == "Night Bot" && it.site == "10080" } }, "locked asks: and in its activity log")
    check(a.auto.endLoginAccess(ask3) && eventually { bot.auto.grantedLogin(mail.id) == null }, "locked asks: End access ends it")

    // A changed password reaches what the locked phones keep; a bot removed leaves it.
    a.entry(mail.id)!!.let { a.vault!!.edit(it, it.host, it.username, "n3w-mail", it.notes, it.quick) }
    check(eventually { opened(c).firstOrNull { it.id == botId }?.logins?.any { it.id == mail.id && it.password == "n3w-mail" } == true }, "locked asks: a changed password reaches the locked phone")
    bot.auto.stop()
    a.vault!!.removeMember(botId)
    check(eventually { listOf(a, c).all { d -> d.store.lockedBots == null } }, "locked asks: a bot removed leaves nothing kept")
    check(eventually { !knows() && c.vaults.mainRoster()!!.membersGone?.containsKey(botId) == true }, "locked asks: and the locked phone knows it was removed")
    hears(withBot)
    check(!knows(), "locked asks: an older list from another phone does not bring it back")
    hears(withBot.copy(membersGone = null))
    check(!knows(), "locked asks: nor does one from an older version")
    a.vault!!.delete(a.entry(key.id)!!)
}

private fun randomKey(): ByteArray = toX963(p256Pair().public)
