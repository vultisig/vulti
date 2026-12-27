// The decoy vault and the activity box.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

/**
 * The decoy vault (APP-PROTOCOL.md "The decoy vault"). [a] and [b] hold the
 * vault "main" of [hub] and, since setup, its decoy vault.
 */
fun decoyTest(net: LocalNet, hub: TestHub, a: Device, b: Device, bankId: String) {
    val decoyBytes = hub.decoyVault.toBytes()
    val slotsA = a.store.slotCount
    val slotsB = b.store.slotCount

    // ---- any other name opens the decoy vault, on host and guest ----
    b.biometrics()
    b.quick.saveLocked("held.example", "h", "h3ld") // a locked save for the main vault, waiting in the inbox
    val quickA = a.store.quick
    val writesA = a.store.quickWrites
    val writesB = b.store.quickWrites
    val rebuildsA = a.quick.rebuilds
    val mainLogA = a.stored("main")!!.log
    val approvalsA = a.approvals
    check(unlockBoth(a, b, " Holiday"), "decoy: a name that is not the vault's unlocks all the same, on host and guest")
    check(a.approvals - approvalsA == 1 && splitQr(a.qr!!).vaultName == "holiday" && a.vault!!.slot.name == "holiday" && b.vault!!.slot.name == "holiday",
        "decoy: one approval, and the QR and the unlocked vault carry the name as typed")
    check(a.vault!!.isDecoy && b.vault!!.isDecoy && a.vault!!.vaultBytes.contentEquals(decoyBytes) && b.vault!!.vaultBytes.contentEquals(decoyBytes),
        "decoy: what both opened is the decoy vault")
    check(a.link!!.peerName == "Pixel B" && b.link!!.peerName == "Pixel A" && b.unlockingWith == "Pixel A", "decoy: linked and named like any unlock")
    check(eventually { a.vault!!.ready && b.vault!!.ready } && a.entries().isEmpty() && b.entries().isEmpty() &&
        a.vault!!.contents.pending.isEmpty(), "decoy: it starts empty")
    check(a.vault!!.contents.devices.any { it.id.toInt() == 1 && it.name == "Pixel A" },
        "decoy: Settings shows the same devices and sync times as the real vault")
    check(eventually { a.vault!!.contents.decoy != null && b.vault!!.contents.decoy != null } &&
        a.vault!!.contents.decoy!!.let { it.vault.isEmpty() && it.ids.isEmpty() } && b.vault!!.contents.decoy!!.vault.isEmpty(),
        "decoy: like a real vault it has a decoy state, one that names no vault and has no ids")
    val scratch = a.vault!!.add("scratch.example", "s", "1", "")
    check(eventually { b.entry(scratch.id)?.password == "1" }, "decoy: it is an ordinary vault; an entry added in it syncs over the link")
    val decoyBlobA = a.decoyStored()!!
    check(a.vault!!.setInDecoy(a.entry(scratch.id)!!, true) && a.vault!!.decoyIds() == setOf(scratch.id) &&
        eventually { b.vault!!.decoyIds() == setOf(scratch.id) } && a.entries().single().id == scratch.id,
        "decoy: Show in decoy works inside it as in a real vault: the mark is in its own state and syncs")
    check(!a.vault!!.setInDecoy(a.entry(scratch.id)!!, true) && a.vault!!.setInDecoy(a.entry(scratch.id)!!, false) && a.vault!!.decoyIds().isEmpty() &&
        a.vault!!.setInDecoy(a.entry(scratch.id)!!, true) && a.vault!!.contents.decoy!!.vault.isEmpty(),
        "decoy: and off and on again; its state still names no vault")
    check(a.vault!!.decoySlot == null && a.decoyStored()!!.vault.contentEquals(decoyBlobA.vault) && a.stored("main")!!.log.contentEquals(mainLogA),
        "decoy: none of the real vault's upkeep runs in it: no other slot, and the real vault's blob is untouched")
    a.biometrics(); a.quick.rebuildIfApproved()
    check(!a.quick.isDirty && a.quick.rebuilds == rebuildsA && a.store.quickWrites == writesA && a.store.quick === quickA && b.store.quickWrites == writesB,
        "decoy: it never touches the quick store")
    check(b.store.inboxCount == 1 && b.entries().none { it.host == "held.example" } && !a.vaults.isHomeVault(decoyBytes),
        "decoy: it is never the main vault; the locked save stays in the inbox")
    a.biometrics()
    check(a.quick.lookup("scratch.example").isEmpty(), "decoy: Get does not see it")
    check(a.store.slotCount == slotsA && b.store.slotCount == slotsB, "decoy: unlocking it adds no slot")
    a.lock(); b.lock()

    // ---- the right name, by the same steps, opens the real vault on both ----
    check(unlockBoth(a, b) && !a.vault!!.isDecoy && !b.vault!!.isDecoy && a.vault!!.vaultBytes.contentEquals(hub.vault.toBytes()),
        "decoy: the right name on the host opens the real vault on host and guest")
    check(eventually { same(a.entries(), b.entries()) && a.entries().any { it.id == bankId } && a.entries().any { it.host == "held.example" } } &&
        b.store.inboxCount == 0, "decoy: the real unlock has the real entries and takes the locked save from the inbox")
    check(eventually { a.vault!!.contents.decoy != null && b.vault!!.contents.decoy != null } &&
        a.vault!!.contents.decoy!!.vault.contentEquals(decoyBytes) && b.vault!!.contents.decoy!!.vault.contentEquals(decoyBytes) &&
        a.vault!!.decoyIds().isEmpty(), "decoy: the real vault's state names the decoy vault the Mac made; the mark set inside the decoy changed nothing in it")
    check(a.entries().none { it.id == "vulti-decoy" } && a.entries().none { it.host == "scratch.example" },
        "decoy: its record is never among the real vault's entries, nor is anything from the decoy")
    check(eventually { decoyShows(hub, a)?.isEmpty() == true && decoyShows(hub, b)?.isEmpty() == true },
        "decoy: what was added inside the decoy is overwritten by the next real unlock, on both phones")

    // ---- the real vault decides what the decoy shows ----
    val shown = a.vault!!.add("news.example", "reader", "n3ws", "harmless")
    check(eventually { b.entry(shown.id) != null } && decoyShows(hub, a)!!.isEmpty(), "decoy: a new login is not in the decoy until it is chosen")
    val listBefore = a.entries()
    check(a.vault!!.setInDecoy(a.entry(shown.id)!!, true) && a.vault!!.decoyIds() == setOf(shown.id) && a.entries().map(::comparable) == listBefore.map(::comparable),
        "decoy: Add to decoy marks the entry; the list itself is unchanged")
    val copyA = decoyShows(hub, a)!!.singleOrNull()
    check(copyA != null && copyA.id == shown.id && copyA.host == "news.example" && copyA.username == "reader" && copyA.password == "n3ws" &&
        copyA.notes == "harmless" && !copyA.quick && copyA.file == null, "decoy: the chosen login is in this phone's decoy vault at once")
    val decoyHealth = Health(fetch = { error("no network in tests") }).report(decoyShows(hub, a)!!)
    check(decoyHealth.checked == 1u && decoyHealth.weak == 1u && decoyHealth.logins.single().id == shown.id,
        "decoy: password health works the same on what the decoy holds (n3ws is weak)")
    check(eventually { b.vault!!.decoyIds() == setOf(shown.id) && decoyShows(hub, b)?.singleOrNull()?.password == "n3ws" },
        "decoy: after sync the linked phone marks it too and has it in its own decoy slot")
    check(!a.vault!!.setInDecoy(a.entry(shown.id)!!, true) && a.vault!!.decoyIds() == setOf(shown.id), "decoy: adding it twice changes nothing")
    b.vault!!.edit(b.entry(shown.id)!!, "news.example", "reader", "n3ws-2", "harmless", true)
    check(eventually { decoyShows(hub, a)?.singleOrNull()?.password == "n3ws-2" && decoyShows(hub, b)?.singleOrNull()?.password == "n3ws-2" },
        "decoy: a password changed in the real vault (on the other phone) changes the decoy copy on both")
    // The decoy slots can show the edit before this phone's real vault has reconciled it.
    check(eventually { a.entry(shown.id)?.passwordHistory?.firstOrNull()?.password == "n3ws" } &&
        decoyShows(hub, a)?.singleOrNull()?.passwordHistory?.isEmpty() == true &&
        decoyShows(hub, b)?.singleOrNull()?.passwordHistory?.isEmpty() == true,
        "decoy: the real login keeps the replaced password in its history; the decoy copy has none")

    // A file is never in the decoy: not offered, and not copied even if a record lists it.
    val paper = a.vault!!.addFile("paper", "paper.txt", "text/plain", "not for the decoy".toByteArray(), "")
    check(throws<ProtocolException> { a.vault!!.setInDecoy(a.entry(paper.id)!!, true) } && a.vault!!.decoyIds() == setOf(shown.id),
        "decoy: a file cannot be added to the decoy")
    val st = a.vault!!.contents.decoy!!
    val forged = VaultLog().also {
        it.add(hub.unlocked.sealEntry(hub.vault, decoyEntry(st.copy(ids = st.ids + paper.id, updatedAt = st.updatedAt + 5u))))
    }
    a.vault!!.applyDelta(forged.deltaFor(VaultLog().summary()))
    check(a.vault!!.decoyIds() == setOf(shown.id, paper.id) && decoyShows(hub, a)!!.map { it.id } == listOf(shown.id),
        "decoy: a file listed in the decoy state by another device is still never mirrored")
    a.vault!!.add("carrier.example", "c", "1", "") // the next change on this phone takes that record to the other one
    check(eventually { b.vault!!.decoyIds() == setOf(shown.id, paper.id) && decoyShows(hub, b)?.map { it.id } == listOf(shown.id) },
        "decoy: nor on the linked phone")

    val second = b.vault!!.add("weather.example", "w", "sunny", "")
    check(eventually { a.entry(second.id) != null } && b.vault!!.setInDecoy(b.entry(second.id)!!, true) &&
        eventually { decoyShows(hub, a)?.map { it.host }?.toSet() == setOf("news.example", "weather.example") },
        "decoy: the other phone can add to the decoy as well")
    b.vault!!.delete(b.entry(second.id)!!)
    check(eventually { decoyShows(hub, a)?.map { it.id } == listOf(shown.id) && decoyShows(hub, b)?.map { it.id } == listOf(shown.id) } &&
        eventually { second.id !in a.vault!!.decoyIds() }, "decoy: a login deleted from the real vault leaves the decoy")
    check(a.vault!!.setInDecoy(a.entry(shown.id)!!, false) && shown.id !in a.vault!!.decoyIds() && decoyShows(hub, a)!!.isEmpty() &&
        eventually { shown.id !in b.vault!!.decoyIds() && decoyShows(hub, b)?.isEmpty() == true } && a.entry(shown.id) != null,
        "decoy: Remove from decoy takes it out of the decoy on both phones and leaves the real login")
    a.vault!!.setInDecoy(a.entry(shown.id)!!, true)
    check(eventually { decoyShows(hub, b)?.singleOrNull()?.password == "n3ws-2" }, "decoy: and back in again")
    check(a.store.slotCount == slotsA && b.store.slotCount == slotsB, "decoy: keeping it up to date adds no slot")
    a.lock(); b.lock()

    // ---- what a wrong name shows now ----
    check(unlockBoth(b, a, "mian") && a.vault!!.isDecoy && b.vault!!.isDecoy, "decoy: a wrong name with the phones the other way round")
    check(eventually { a.vault!!.ready && b.vault!!.ready && a.entries().size == 1 && b.entries().size == 1 } &&
        a.entries().single().let { it.id == shown.id && it.password == "n3ws-2" } && same(a.entries(), b.entries()) &&
        eventually { a.vault!!.contents.decoy?.vault?.isEmpty() == true && a.vault!!.decoyIds().isEmpty() && b.vault!!.decoyIds().isEmpty() },
        "decoy: after the real unlock it shows exactly the chosen login (what was added and marked inside it is gone), and nothing of the rest")
    check(b.vault!!.setInDecoy(b.entry(shown.id)!!, true) && eventually { a.vault!!.decoyIds() == setOf(shown.id) },
        "decoy: its own marks go on working")
    a.lock(); b.lock()
    check(unlockBoth(a, b) && eventually { a.vault!!.ready && a.vault!!.decoyIds() == setOf(shown.id, paper.id) && same(a.entries(), b.entries()) } &&
        eventually { decoyShows(hub, a)?.map { it.id } == listOf(shown.id) && decoyShows(hub, b)?.map { it.id } == listOf(shown.id) },
        "decoy: another real unlock leaves the decoy's entries exactly the chosen ones")
    a.lock(); b.lock()
    check(unlockBoth(a, b, "third name") && eventually { a.vault!!.ready && a.entries().singleOrNull()?.id == shown.id && a.vault!!.decoyIds() == setOf(shown.id) },
        "decoy: and the mark made inside the decoy on an entry that is still there is kept")
    a.lock(); b.lock()

    // ---- as guest of the Mac: the name in its QR decides, too ----
    val decoyChallenge = hub.decoyVault.unlockChallenge()
    val outM = b.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), "not main"))
    val pM = hub.opened.next()
    pM.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(decoyChallenge), "name" to hub.name))
    val partM = hub.expect(pM, "partial")
    val macDecoy = hub.decoyVault.unlock(hub.share.publicShares(), listOf(hub.share.partialUnlock(decoyChallenge), partM.bytes("partial")))
    pM.send(mapOf("t" to "partial", "partial" to B64.encode(hub.share.partialUnlock(decoyChallenge))))
    val oM = outM.next()
    check(b.adopt(oM) && b.vault!!.isDecoy && b.finding == hub.name &&
        macDecoy.reconcile(hub.decoyVault, VaultLog.fromBytes(b.decoyStored()!!.log), nowSeconds().toULong()).entries.map { it.id } == listOf(shown.id),
        "decoy: a Mac showing a code for another name unlocks the decoy vault with the phone, by the normal protocol ($oM)")
    b.lock()
    pM.conn.close()
    val outN = b.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), "not main"))
    val pN = hub.opened.next()
    pN.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(hub.vault.unlockChallenge()), "name" to hub.name))
    hub.expect(pN, "error")
    check(outN.next() is Outcome.Failed, "decoy: the real vault's challenge under another name is refused (the decoy's key does not open the real vault)")
    pN.conn.close()

    // ---- two phones that unlock before the Mac's record reached them keep the decoy the Mac made ----
    val hub2 = net.hub("Second Mac")
    val c = Device("Pixel C", net)
    val d = Device("Pixel D", net)
    check(setupVault(hub2, c, d, "family"), "decoy: another Mac and two more phones set up")
    check(unlockBoth(c, d, "family") && eventually { c.vault!!.contents.decoy != null && d.vault!!.contents.decoy != null } &&
        c.vault!!.contents.decoy!!.vault.contentEquals(hub2.decoyVault.toBytes()) && d.vault!!.contents.decoy!!.vault.contentEquals(hub2.decoyVault.toBytes()),
        "decoy: phones that unlock before the Mac's record reached them record the decoy vault they were given")
    c.lock(); d.lock()

    // ---- a vault from before the decoy vault gets one at its first real unlock ----
    val hub3 = TestHub("Old Mac").also { it.sendDecoy = false }
    net.fixed += HubCandidate(hub3.name, hub3.address)
    val e = Device("Pixel E", net)
    check(e.store.slotCount in 5..11 && e.vaults.hasNoVault(), "no vault: a phone that never had one is known to, after the app's first start made its fillers")
    val f = Device("Pixel F", net)
    val fillersE = e.store.slotCount
    check(setupVault(hub3, e, f, "old") && e.store.slotCount == fillersE + 1 && e.decoyStored() == null,
        "old vault: set up by a Mac that sends no decoy: one slot, no decoy vault")
    check(e.host("anything").next() == Outcome.Failed("no vault") && e.stored("old") != null,
        "old vault: until its first unlock another name has nothing to open")
    check(unlockBoth(e, f, "old") && !e.vault!!.isDecoy, "old vault: unlocks by its name")
    check(eventually {
        val de = e.vault!!.contents.decoy; val df = f.vault!!.contents.decoy
        de != null && df != null && de.vault.contentEquals(df.vault) &&
            e.decoyStored()?.vault?.contentEquals(de.vault) == true && f.decoyStored()?.vault?.contentEquals(de.vault) == true
    }, "old vault: its first real unlock creates the decoy; both phones end with the same one, in their decoy slots")
    check(e.store.slotCount == fillersE + 2 && runCatching { hub3.unlocked.openDecoy(Vault.fromBytes(e.vault!!.contents.decoy!!.vault)) }.isSuccess,
        "old vault: the new decoy is this vault's (its key opens it) and takes one slot")
    val oldLogin = e.vault!!.add("old.example", "o", "0ld", "")
    e.vault!!.setInDecoy(e.entry(oldLogin.id)!!, true)
    check(eventually { decoyShows(hub3, f)?.singleOrNull()?.password == "0ld" }, "old vault: and it is managed like any other")
    e.lock(); f.lock()
    check(unlockBoth(f, e, "older") && e.vault!!.isDecoy && eventually { e.entries().singleOrNull()?.host == "old.example" && same(e.entries(), f.entries()) },
        "old vault: now another name opens its decoy on both phones")
    e.lock(); f.lock()

    // ---- delete removes the vault and its decoy vault ----
    val slotsE = e.store.slotCount
    e.biometrics()
    val at = e.vaults.locate("old")
    check(!at.isDecoy && at.hasVault && at.decoy?.state != null, "delete: the name finds the vault, and its decoy slot with it")
    val eHadMain = e.vaults.hasVault()
    check(!e.vaults.hasNoVault(), "no vault: a phone with a vault is not marked empty")
    e.vaults.delete(at.slot, emptyList(), at.decoy)
    check(e.vaults.hasNoVault() == eHadMain, "no vault: deleting the main vault marks the phone empty (home: Scan and Add vault only)")
    check(e.store.slotCount == slotsE && e.stored("old") == null && e.decoyStored() == null && !e.vaults.hasVault(),
        "delete: the vault's slot and the decoy slot are gone, a filler in place of each: the slot count stays")
    check(e.host("old").next() == Outcome.Failed("no vault") && e.host("older").next() == Outcome.Failed("no vault"),
        "delete: no name opens anything on that phone now")
    check(f.stored("old") != null && f.decoyStored() != null, "delete: the other phone keeps both")

    // ---- Delete vault asked for in the decoy vault: the whole device state goes ----
    f.biometrics()
    f.quick.saveLocked("waiting.example", "w", "1")
    val strayBlob = sealFile(randomBytes(1_000))
    f.store.blobs[strayBlob.blobId] = strayBlob.blob
    f.biometrics()
    val inDecoy = f.vaults.locate("some other name")
    check(inDecoy.isDecoy && inDecoy.hasVault && f.vaults.hasVault() && f.store.quick != null && f.store.inboxCount == 1,
        "wipe: the phone has a vault, a main vault with quick store and inbox, and the decoy is what the name opened")
    check(!f.vaults.hasNoVault(), "no vault: not before the wipe")
    f.vaults.wipe(inDecoy.slot)
    check(f.vaults.hasNoVault(), "no vault: after Delete vault in the decoy, the phone is marked empty")
    check(f.store.slotCount in 5..11 && f.stored("old") == null && f.decoyStored() == null && !f.vaults.hasVault() && f.store.main == null &&
        f.store.quick == null && f.store.inboxCount == 0 && f.store.blobs.isEmpty(),
        "wipe: Delete vault in the decoy leaves fresh fillers only: no vault, no decoy, no main vault, quick store, inbox or blobs")
    check(f.host("old").next() == Outcome.Failed("no vault") && f.host("some other name").next() == Outcome.Failed("no vault") &&
        f.scan(hub3.offer(SessionPurpose.UNLOCK, null, "old")).next() == Outcome.Failed("no vault"),
        "wipe: nothing is openable by any name, as host or guest")
    f.biometrics()
    check(f.quick.lookup("old.example").isEmpty() && f.vaults.locate("fresh").let { l -> l.isEmpty.also { l.close() } },
        "wipe: Get finds nothing, and the phone can be set up again")
}

/**
 * SPEC.md 6.19: locked events go sealed into the activity box and only an
 * unlocked vault reads them; the decoy vault shows the same kind of rows and
 * no real site, and a decoy unlock leaves the box as it was.
 */
fun activityTest(a: Device, b: Device) {
    val size = activityBoxSize().toInt()
    check(a.store.activity?.size == size && b.store.activity?.size == size,
        "activity: every phone with a main vault has an activity box, all of one size")
    // Locked on B: a Get that finds, a Get that finds nothing, a locked Add, a refused Get.
    var t = 1000.0
    var state: String? = null
    val tier = QuickTier(b.vaults, b.key, authWindowMs = 2_000, throttle = GetThrottle({ state }, { state = it }, { t }))
    fun approve() { b.approvals++; b.key.authenticate(); tier.approved() }
    approve(); val found = tier.find("bank.com")
    approve(); tier.find("nowhere-at-all.example")
    // As New login from the share sheet saves it: the shared address is the login page.
    approve(); tier.saveLocked("activity-add.example", "act", "act-pw",
        loginUrl = normalizeLoginUrl("https://jo:pw@Activity-Add.example/signin?next=/home#form", "activity-add.example"))
    // A passkey made and used while locked: the sign-in is a line of activity.
    approve(); tier.createPasskey("activity-pk.example", "act", byteArrayOf(9), emptyList())
    approve(); val signedIn = tier.passkeys("activity-pk.example", emptyList())
    for (i in 0 until 4) { approve(); tier.find("miss$i.example") }
    val refused = throws<GetThrottledException> { tier.find("one-more.example") }
    try { tier.find("and-another.example") } catch (e: GetThrottledException) {} // refused again at once: not recorded twice
    val locked = b.store.activity!!
    val text = String(locked, Charsets.ISO_8859_1)
    check(found.isNotEmpty() && signedIn.size == 1 && refused && locked.size == size && "bank.com" !in text && "activity-add" !in text,
        "activity: locked events go into the box sealed: the same size, nothing readable")

    fun lines(d: Device) = d.vault?.contents?.activity.orEmpty().map { activityLine(it) }
    fun count(l: List<String>, s: String) = l.count { it == s }

    check(unlockBoth(a, b) && !b.vault!!.isDecoy, "activity: the real vault unlocks")
    val want = listOf("Get for bank.com", "Get found nothing", "Locked Add for activity-add.example", "Get refused (too many tries)", "Unlocked with Pixel A",
        "Passkey sign-in for activity-pk.example")
    check(eventually { lines(b).containsAll(want) }, "activity: the phone's unlock reads what happened while it was locked: ${lines(b)}")
    check(eventually { lines(a).containsAll(want) && "Unlocked with Pixel B" in lines(a) },
        "activity: the other phone shows those events too (synced), and its own unlock: ${lines(a)}")
    check(eventually { listOf(a, b).all { d -> d.entries().firstOrNull { it.host == "activity-add.example" }?.loginUrl == "https://activity-add.example/signin" } },
        "login page: a locked save brings it into the vault, on both phones, without the query, fragment or credentials")
    val events = a.vault!!.contents.activity
    check(events.count { it.kind == "get_refused" } == 1, "activity: a refusal is recorded once per 10 minutes")
    check(events.filter { it.kind == "add" && it.site == "activity-add.example" }.map { it.device.toInt() } == listOf(3) && events.any { it.kind == "unlock" && it.device.toInt() == 2 },
        "activity: each event says which device it happened on")
    check(events.zipWithNext().all { (x, y) -> x.at >= y.at }, "activity: newest first")
    check(eventually { a.vault!!.contents.activity.map { it.id }.toSet() == b.vault!!.contents.activity.map { it.id }.toSet() },
        "activity: both phones show the same list: A ${lines(a)} / B ${lines(b)}")
    Thread.sleep(500)
    a.lock(); b.lock()
    val afterReal = b.store.activity!!.copyOf()

    // A wrong name: the decoy vault, which leaves the box exactly as it was.
    check(unlockBoth(a, b, "a wrong name") && b.vault!!.isDecoy, "activity: a wrong name opens the decoy vault")
    check(eventually { "Unlocked with Pixel A" in lines(b) && "Get refused (too many tries)" in lines(b) },
        "activity: the decoy vault records its own unlock, and has the refusal: ${lines(b)}")
    val dl = lines(b)
    check(dl.none { "bank.com" in it || "activity-add" in it || "Locked" in it || "decoy" in it } && "Get found nothing" in dl,
        "activity: inside the decoy the list has the same kind of rows, and no real site: $dl")
    Thread.sleep(500)
    a.lock(); b.lock()
    check(b.store.activity!!.contentEquals(afterReal), "activity: a decoy unlock does not change the box")

    // A refusal made now reaches the decoy straight from the box, as the real vault's.
    t += 700
    try { approve(); tier.find("late-miss.example") } catch (e: GetThrottledException) {}
    try { tier.find("late.example") } catch (e: GetThrottledException) {}
    check(unlockBoth(a, b, "another wrong name") && eventually { count(lines(b), "Get refused (too many tries)") == 2 },
        "activity: the decoy reads the new refusal from the box itself: ${lines(b)}")
    Thread.sleep(300)
    a.lock(); b.lock()
    check(unlockBoth(a, b) && eventually { count(lines(b), "Get refused (too many tries)") == 2 },
        "activity: the real vault shows the same refusals")
    check(eventually { "In the decoy vault: Unlocked with Pixel A" in lines(a) },
        "activity: the owner sees that the decoy vault was opened, and with which device")
    Thread.sleep(500)
    a.lock(); b.lock()

    // The bound: the box keeps its size, the list its length.
    // Each a second apart (events alike to the second are one), and newer than anything before.
    val base = nowSeconds()
    repeat(activityBoxCells().toInt() + 30) { b.vaults.recordActivity("get_none", now = base + 1 + it) }
    check(b.store.activity!!.size == size, "activity: the box keeps its size however much happens")
    check(unlockBoth(a, b) && eventually { count(lines(b), "Get found nothing") > 20 }, "activity: the new events are read")
    val shown = b.vault!!.contents.activity.size
    check(shown <= activityMaxShown().toInt(), "activity: at most ${activityMaxShown()} events are kept ($shown)")
    Thread.sleep(300)
    a.lock(); b.lock()
}

/**
 * Settings, "Use retired logins as decoy" (SPEC.md 6.12): the decoy vault, its
 * quick store (Get held) and the linked phone follow the setting.
 * Run alone with android/engine-test/run.sh retireddecoy.
 */
fun retiredDecoyTest(net: LocalNet) {
    val hub = net.hub("Retired Mac")
    val a = Device("Pixel R1", net); val b = Device("Pixel R2", net)
    check(setupVault(hub, a, b, "main") && unlockBoth(a, b), "retired decoy: two phones unlocked and linked")
    val picked = a.vault!!.add("picked.example", "p", "p1cked", "")
    val old = a.vault!!.add("old-shop.example", "o", "0ld-shop", "")
    check(eventually { b.entry(picked.id) != null && b.entry(old.id) != null && a.vault!!.contents.decoy != null }, "retired decoy: two logins on both")
    a.vault!!.setInDecoy(a.entry(picked.id)!!, true)
    a.vault!!.setRetired(a.entry(old.id)!!, true)
    check(a.vault!!.decoyRetired() && eventually { decoyShows(hub, a)?.map { it.id }?.toSet() == setOf(picked.id, old.id) },
        "retired decoy: on by default; a retired login is in the decoy")
    check(a.vault!!.setDecoyRetired(false) && !a.vault!!.decoyRetired() && eventually { decoyShows(hub, a)?.map { it.id } == listOf(picked.id) },
        "retired decoy: off, a retired login is not in the decoy")

    check(a.vault!!.setDecoyRetired(true) && !a.vault!!.setDecoyRetired(true) && a.vault!!.decoyRetired() &&
        a.vault!!.decoyIds() == setOf(picked.id, old.id) && a.vault!!.contents.decoy!!.ids == listOf(picked.id),
        "retired decoy: on, the decoy shows the chosen login and the retired one; the marks stay as chosen")
    check(eventually { decoyShows(hub, a)?.map { it.id }?.toSet() == setOf(picked.id, old.id) } &&
        decoyShows(hub, a)!!.all { it.retiredAt == 0uL } && decoyShows(hub, a)!!.first { it.id == old.id }.password == "0ld-shop",
        "retired decoy: the retired login is copied into the decoy as a login in use")
    check(eventually { b.vault!!.decoyRetired() && decoyShows(hub, b)?.map { it.id }?.toSet() == setOf(picked.id, old.id) },
        "retired decoy: the setting syncs, and the linked phone's decoy shows the same (b: ${b.vault!!.decoyRetired()} ${b.vault!!.contents.decoy?.updatedAt} a: ${a.vault!!.contents.decoy?.updatedAt} shows ${decoyShows(hub, b)?.size} entries ${b.entries().size} retired ${b.entry(old.id)?.retiredAt})")
    check((a.entry(old.id)?.retiredAt ?: 0u) > 0u, "retired decoy: in the real vault it stays retired")
    val ids = a.vault!!.decoyIds()
    check(visibleEntries(a.entries(), "", Sort.NAME, Kind.ALL, ids).map { it.id }.toSet() == setOf(picked.id, old.id) &&
        visibleEntries(a.entries(), "", Sort.NAME, Kind.PASSWORDS, ids).map { it.id }.toSet() == setOf(picked.id, old.id) &&
        visibleEntries(a.entries(), "shop", Sort.NAME, Kind.ALL, ids).map { it.id } == listOf(old.id) &&
        visibleEntries(a.entries(), "", Sort.NAME).none { it.id == old.id },
        "retired decoy: the list's decoy tab shows the retired login (by kind and search too); the vault's list still does not")

    // Get held finds it; Get does not.
    a.rebuildQuick()
    a.biometrics()
    val held = a.quick.findDecoy("old-shop.example")
    a.biometrics()
    val get = a.quick.find("old-shop.example")
    check(held.singleOrNull()?.password == "0ld-shop" && get.isEmpty(),
        "retired decoy: Get held finds the retired login, Get still does not (${held.size}, ${get.size})")

    // Retiring another login while on puts it in the decoy too.
    val later = b.vault!!.add("later.example", "l", "l4ter", "")
    check(eventually { a.entry(later.id) != null }, "retired decoy: a third login reaches A")
    b.vault!!.setRetired(b.entry(later.id)!!, true)
    check(eventually { decoyShows(hub, a)?.any { it.id == later.id } == true && a.vault!!.decoyIds().contains(later.id) },
        "retired decoy: a login retired later shows in the decoy as well")

    // The decoy vault itself shows them as ordinary logins.
    a.lock(); b.lock()
    check(unlockBoth(a, b, "another") && a.vault!!.isDecoy &&
        eventually { a.vault!!.ready && a.entries().map { it.id }.toSet() == setOf(picked.id, old.id, later.id) } &&
        visibleEntries(a.entries(), "", Sort.NAME).size == 3,
        "retired decoy: unlocked with another name, all three are in its list")
    a.lock(); b.lock()

    // Off: back to the chosen ones only, on both phones and in Get held.
    check(unlockBoth(a, b) && eventually { a.vault!!.ready && a.vault!!.decoyRetired() } && b.vault!!.setDecoyRetired(false),
        "retired decoy: turned off on the other phone")
    check(eventually { !a.vault!!.decoyRetired() && a.vault!!.decoyIds() == setOf(picked.id) &&
        decoyShows(hub, a)?.map { it.id } == listOf(picked.id) && decoyShows(hub, b)?.map { it.id } == listOf(picked.id) },
        "retired decoy: off, the decoy shows only the chosen login again, on both")
    a.rebuildQuick()
    a.biometrics()
    check(a.quick.findDecoy("old-shop.example").isEmpty(), "retired decoy: and Get held no longer finds the retired login")
    a.lock(); b.lock()
}

/**
 * A rebuild still running when the vault locks or stops being the main vault
 * ("Use for Get and Add" off; a sync's rebuild runs on the link's thread)
 * writes nothing. Run alone with android/engine-test/run.sh quickrace.
 */
fun quickRaceTest(net: LocalNet) {
    val hub = net.hub("Race Mac")
    val a = Device("Pixel Q1", net); val b = Device("Pixel Q2", net)
    check(setupVault(hub, a, b, "main") && unlockBoth(a, b), "quick race: two phones unlocked and linked")
    a.vault!!.add("race.example", "r", "r4ce", "")
    check(eventually { a.vaults.hasVault() && !a.quick.isDirty }, "quick race: the main vault's store is up to date")
    // A second tier on the same store, whose first key operation (mid-rebuild: a new memo
    // knows no site) is when the user turns "Use for Get and Add" off.
    var tier: QuickTier? = null
    var writes = -1 // after clearMain, which itself removes the store (one write)
    var hook: (() -> Unit)? = { a.vaults.forgetVaultForTest(); writes = a.store.quickWrites; tier!!.locked() }
    val key = object : uniffi.vulti_ffi.DeviceKeyProvider {
        override fun ecdh(peerPublicKey: ByteArray): ByteArray { hook?.also { hook = null }?.invoke(); return a.key.ecdh(peerPublicKey) }
    }
    val q = QuickTier(a.vaults, key, authWindowMs = 60_000, publicKey = { a.key.publicKey })
    tier = q
    a.key.authenticate(); q.approved()
    q.noteEntries(a.vault!!.vaultBytes, a.entries(), a.vault)
    q.rebuildIfApproved()
    check(hook == null && !a.vaults.hasVault(), "quick race: the vault stopped being main during the rebuild")
    check(q.rebuilds == 0 && a.store.quickWrites == writes && a.store.quick == null,
        "quick race: the rebuild that was running writes no quick store (${a.store.quickWrites - writes} writes)")
    a.lock(); b.lock()
}
