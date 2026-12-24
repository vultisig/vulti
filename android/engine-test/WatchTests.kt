// The phone and its watch (docs/APP-PROTOCOL.md "A watch and its phone"):
// both sides in Kotlin over a link in memory, with made-up radios.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/** One end of a link in memory. Small messages, so that everything goes in parts. */
private class MemLink(override val maxMessage: Int = 700) : MessageLink {
    @Volatile var peer: WatchLink? = null
    /** Loses the nth message from now on (0: none). */
    @Volatile var lose = 0
    /** A stream's data is taken as delivered and never arrives (offers, opens and closes go through). */
    @Volatile var holdData = false
    /** Set: a stream's data waits here before it arrives. */
    @Volatile var hold: java.util.concurrent.CountDownLatch? = null
    override fun send(message: ByteArray) {
        check(message.size <= maxMessage) { "message too large" }
        val to = peer ?: throw java.io.IOException("not reachable")
        // Kind 4, a stream's data: offers still go.
        if (holdData && message[0].toInt() == 4) return
        if (message[0].toInt() == 4) hold?.await()
        if (lose > 0 && --lose == 0) return
        to.received(message)
    }
}

/** A watch paired with [phone]: the watch app's engine, answering Yes as [name]. */
private class TestWatch(val name: String = "Al's watch", make: (WatchLink, NearRadio) -> CosignPhone) {
    constructor(phone: Device, name: String = "Al's watch") : this(name, { l, r -> CosignPhone(l, { phone.identity }, phone.vaults, r, { phone.name }) })

    val toPhone = MemLink(); val toWatch = MemLink()
    private val phoneLink = WatchLink(toWatch)
    val watchLink = WatchLink(toPhone)
    val secrets = MemorySecrets()
    val radio = FakeRadio()
    val identity = SoftwareIdentity()
    @Volatile var front = true
    @Volatile var says: String? = name
    @Volatile var declined = false
    val asked = LinkedBlockingQueue<String>()
    val joined = LinkedBlockingQueue<Any>()
    val events = LinkedBlockingQueue<CosignerServe.Event>()
    val phone = make(phoneLink, radio)
    val watch = CosignWatch(watchLink, { identity }, CosignerStore(secrets), radio, object : CosignWatch.Hooks {
        override fun ask(host: String): String? { asked.put(host); return says }
        override fun joined(error: Throwable?) { joined.put(error ?: "ok") }
        override fun changed() {}
        override fun event(e: CosignerServe.Event) { events.put(e) }
        override val foreground get() = front
    })
    init {
        phoneLink.onDeclined = { declined = true }
        reach(true)
    }
    fun reach(on: Boolean) { toPhone.peer = if (on) phoneLink else null; toWatch.peer = if (on) watchLink else null; phone.setActive(on); if (!on) watchLink.closeAll() }
    fun stop() { reach(false); watch.close() }
}

private fun streams() {
    val a = MemLink(); val b = MemLink()
    val phone = WatchLink(a); val watch = WatchLink(b)
    a.peer = watch; b.peer = phone
    val got = LinkedBlockingQueue<FrameConnection>()
    phone.onStream = { got.put(it) }
    val w = watch.open(); val p = got.next()
    val big = "x".repeat(50_000)
    val writers = (0..3).map { n -> thread { repeat(5) { w.send(mapOf("t" to "m", "n" to n, "i" to it, "big" to big)) } } }
    val seen = (0 until 20).map { p.receive() }
    writers.forEach { it.join() }
    check(seen.all { it["big"] == big } && (0..3).all { n -> seen.filter { (it["n"] as Number).toInt() == n }.map { (it["i"] as Number).toInt() } == (0..4).toList() },
        "watch link: four writers' long messages arrive whole and in order")
    p.send(mapOf("t" to "last")); p.shutdownOutput()
    check(w.receive()["t"] == "last" && throws<java.io.EOFException> { w.receive() }, "watch link: what was sent before the end still arrives, then the end")
    val w2 = watch.open(); val p2 = got.next()
    b.lose = 1
    w2.send(mapOf("t" to "lost")); w2.send(mapOf("t" to "next"))
    check(throws<Exception> { p2.receive() }, "watch link: a lost message ends the stream")
    val w3 = watch.open(); got.next()
    w3.setReadTimeout(100)
    check(throws<java.net.SocketTimeoutException> { w3.receive() }, "watch link: a read ends at its timeout")
    b.peer = null
    w3.send(mapOf("t" to "gone"))
    check(eventually { throws<Exception> { w3.send(mapOf("t" to "again")) } }, "watch link: out of reach, the stream ends")
}

fun watchTest(net: LocalNet) {
    streams()

    // ---- phone + watch + code: a new one-device vault, the code still held here ----
    val m = Device("Pixel Watcher", net)
    m.biometrics()
    val pass = "copper lantern 42"
    val setup = OneDevice.prepare(m.vaults.locate("wrist"), ownIdentity(m.identity))
    val session = OneDevice.commit(m.vaults, setup)
    val e = session.add("solo.example", "ann", "pw-solo", "")
    session.add("bank.example", "al", "pw", "", totp = Totp("JBSWY3DPEHPK3PXP", "", "", 6u, 30u, TotpAlgorithm.SHA1, 0u, false))
    val t = TestWatch(m)
    check(m.async { it.hostWatch(session, t.phone, setup.qrKey, emptyList()) }.next().let { it is Outcome.WatchAdded && it.entry.id == 6 && it.entry.name == "Al's watch" } &&
        t.asked.next() == "Pixel Watcher" && t.joined.next() == "ok", "watch: added with the code in hand, one Yes on the watch and nothing else")
    val st = t.watch.store.all().single()
    check(st.challenges.size == 2 && st.owners.keys == setOf(1) && st.pieces.size == 1, "watch: it answers the vault's and the decoy's challenges, and has the code's piece")
    check(eventually { t.phone.connect(); t.phone.connected == 6 }, "watch: a session opens by itself")

    // A code, as a locked Get asks for it.
    t.phone.sendPieces(session)
    val mine = session.codePieces(session.contents.entries).first { it.host == "bank.example" }.totp!!
    check(t.phone.canGive(mine) == "Al's watch" && t.phone.code(mine)?.secret == "JBSWY3DPEHPK3PXP", "watch: the whole code with its piece")
    check(m.vaults.mainRoster()!!.cosignUsed[6] != null, "watch: when it last helped is kept")
    val coded = session.contents.entries.first { it.host == "bank.example" }.id
    session.lock()

    fun unlock(name: String): VaultSession? {
        m.biometrics()
        val at = m.vaults.locate(name)
        val h = t.phone.unlock(at.slot.state!!)
        return h?.let { m.vaults.openWithPartial(at, it.partial, it.cosigner.id) } ?: run { at.close(); null }
    }
    unlock("wrist").let { v ->
        check(v != null && !v.isDecoy && v.entry(e.id)?.password == "pw-solo" && v.entry(coded) != null, "watch: Unlock opens the vault with it, nothing done on the watch")
        v?.lock()
    }
    unlock("not the name").let { v -> check(v != null && v.isDecoy && v.entry(e.id) == null, "watch: any other name opens the decoy vault the same way"); v?.lock() }
    t.radio.metres = 9.0
    val t0 = System.currentTimeMillis()
    check(unlock("wrist") == null && System.currentTimeMillis() - t0 < 4_000, "watch: too far, no answer within 4 s (then the code)")
    t.radio.metres = 1.0; t.front = false
    check(unlock("wrist") == null, "watch: not on its screen or off the wrist, no answer")
    t.front = true
    t.reach(false)
    check(unlock("wrist") == null && t.phone.connected == null, "watch: out of reach, the code at once")
    t.reach(true)
    check(unlock("wrist")?.also { it.lock() } != null, "watch: back in reach, it helps again")
    // The watch app leaves its screen after the phone sent `finish` and before the watch read it: the phone has a
    // session the watch never had. The watch's close tells the phone, which ends it and offers again.
    t.reach(false)
    t.toWatch.holdData = true
    t.reach(true)
    check(eventually { t.phone.connected == 6 }, "watch: the phone has its session as soon as it sent finish")
    t.watch.close()
    t.toWatch.holdData = false
    check(eventually { t.phone.connected == null }, "watch: a close before the watch had the session ends the phone's too")
    t.watchLink.here()
    check(eventually { t.phone.connected == 6 } && unlock("wrist")?.also { it.lock() } != null, "watch: and the phone offers again when the watch app is back")

    // ---- Remove: the keys change without it ----
    m.biometrics()
    val nk = OneDevice.newKeys(m.vaults.locate("wrist"), setup.qrKey)
    val again = OneDevice.commitNewKeys(m.vaults, nk)!!
    val epoch = m.stored("wrist")!!
    check(t.phone.candidates(epoch).isEmpty() && unlock("wrist") == null, "watch: after a new code and key it opens nothing")
    m.vaults.changeCosigners { CosignerEntry.removing(6, it) }
    t.phone.removed(6)
    check(eventually { t.phone.connected == null } && m.vaults.mainRoster()!!.cosigners.single().gone && m.vaults.mainRoster()!!.cosigners.single().id == 6,
        "watch: removed, its record kept")
    t.says = null
    val no = m.async { it.hostWatch(again.vault, t.phone, again.emergency, emptyList()) }
    check(eventually { t.declined }, "watch: Cancel on the watch reaches the phone")
    m.engine.cancel()
    check(no.next() == Outcome.Cancelled, "watch: and ends the run")
    t.says = "Al's watch"
    val back = m.async { it.hostWatch(again.vault, t.phone, again.emergency, emptyList()) }.next()
    check(back is Outcome.WatchAdded && back.entry.id == 7, "watch: added again it takes a new id ($back)")
    waitFor("the watch's session") { t.phone.connect(); t.phone.connected == 7 }
    t.watch.stop(t.watch.store.all().single().vaultKey)
    check(eventually { m.vaults.mainRoster()!!.cosigners.all { it.gone } } && t.watch.store.all().isEmpty(), "watch: it stops by its own choice, and the phone hears")

    // ---- the same while a session is opening: the phone has it, the watch has not read the phone's last message yet ----
    val third = m.async { it.hostWatch(again.vault, t.phone, again.emergency, emptyList()) }.next()
    check(third is Outcome.WatchAdded, "watch: added once more ($third)")
    waitFor("no session yet") { t.phone.connected == null || run { t.reach(false); t.phone.connected == null } }
    val gate = java.util.concurrent.CountDownLatch(1)
    t.toWatch.hold = gate
    t.reach(true)
    check(eventually { t.phone.connected == (third as Outcome.WatchAdded).entry.id } && !t.watch.connected, "watch: the phone has the session before the watch does")
    t.watch.stop(t.watch.store.all().single().vaultKey)
    t.toWatch.hold = null; gate.countDown()
    check(eventually { m.vaults.mainRoster()!!.cosigners.all { it.gone } }, "watch: stopped while a session was opening, the phone still hears")
    check(eventually { t.phone.connected == null } && !t.watch.connected, "watch: and that session ends")
    again.vault.lock(); t.stop()

    // ---- with the vault's other device: over the link, then by a scan ----
    val hub = net.hub("Watch Mac")
    val a = Device("Pixel WA", net); val b = Device("Pixel WB", net)
    check(setupVault(hub, a, b, "main"), "watch: a vault on three devices")
    val hosting = a.host("main")
    val scanned = b.scan(a.qrs.next())
    check(a.adopt(hosting.next()) && b.adopt(scanned.next()), "watch: two phones unlock together")
    val ta = TestWatch(a)
    fun cosigners(d: Device) = d.vaults.mainRoster()!!.cosigners.filter { !it.gone }.map { it.id }
    val over = a.async { it.hostWatch(a.vault!!, ta.phone, null, listOf(a.link!!)) }.next()
    check(over is Outcome.WatchAdded && eventually { cosigners(b) == listOf(6) }, "watch: over the open link, nothing scanned or pressed on the other phone ($over)")
    check(a.vaults.changeCosigners { CosignerEntry.removing(6, it) }.also { a.vault!!.cosignersChanged() } && eventually { cosigners(b).isEmpty() },
        "watch: a removal reaches the other phone")
    b.lock()
    val run = a.async { it.hostWatch(a.vault!!, ta.phone, null, emptyList()) }
    val other = b.scan(a.cosignQrs.next())
    val got = run.next()
    check(got is Outcome.WatchAdded && other.next() is Outcome.CosignerAdded && cosigners(b) == cosigners(a) && cosigners(a) == listOf(7), "watch: with no link, the other phone scans once ($got)")
    a.lock()
    a.biometrics()
    val at = a.vaults.locate("main")
    val h = ta.phone.unlock(at.slot.state!!)
    val v = h?.let { a.vaults.openWithPartial(at, it.partial, it.cosigner.id) }
    check(v != null && !v.isDecoy && h.near == "uwb", "watch: it unlocks a three-device vault too")
    v?.lock(); ta.stop()
}

/**
 * One phone in two vaults, one watch that helps both ("Homes"): the same
 * site, username and code in each, with different secrets. Each vault's
 * pieces, co-signer record and unlock stay its own, on the phone and on the
 * watch.
 */
fun coupleWatchTest(net: LocalNet) {
    val secA = "JBSWY3DPEHPK3PXP"; val secB = "KRSXG5CTMVRXEZLUKRSXG5CT"
    fun totp(secret: String) = Totp(secret, "", "", 6u, 30u, TotpAlgorithm.SHA1, 0u, false)
    val p = HomePhone("Couple W", net)
    val h0 = p.homes.front
    p.biometrics()
    val setA = OneDevice.prepare(h0.vaults.locate("wrist-a"), ownIdentity(p.identity))
    val sA = OneDevice.commit(h0.vaults, setA)
    val eA = sA.add("bank.example", "sam", "pw-A", "", totp = totp(secA))
    val h1 = p.homes.addSecond()!!
    p.biometrics()
    val setB = OneDevice.prepare(h1.vaults.locate("wrist-b"), ownIdentity(p.identity))
    val sB = OneDevice.commit(h1.vaults, setB)
    check(p.homes.keepNew(h1), "couple watch: a second one-device vault in home 1")
    val eB = sB.add("bank.example", "sam", "pw-B", "", totp = totp(secB))
    val t = TestWatch { l, r -> CosignPhone(l, { p.identity }, h0.vaults, r, { p.name }, front = { p.homes.front.vaults }, all = { p.homes.all.map { it.vaults } }) }
    val addA = p.run(h0) { it.hostWatch(sA, t.phone, setA.qrKey, emptyList()) }.next()
    t.asked.next(); t.joined.next()
    val addB = p.run(h1) { it.hostWatch(sB, t.phone, setB.qrKey, emptyList()) }.next()
    t.asked.next(); t.joined.next()
    fun live(h: Home) = h.vaults.mainRoster()!!.cosigners.filter { !it.gone }
    check(addA is Outcome.WatchAdded && addB is Outcome.WatchAdded && live(h0).size == 1 && live(h1).size == 1 && t.watch.store.all().size == 2,
        "couple watch: the watch is added to each vault, and each home keeps its own record of it ($addA / $addB, ${live(h0).size} ${live(h1).size})")
    val markA = vaultMark(sA.vaultBytes); val markB = vaultMark(sB.vaultBytes)
    fun state(mark: String) = t.watch.store.all().firstOrNull { it.mark == mark }
    check(state(markA) != null && state(markB) != null && state(markA)!!.pieces.keys == setOf(eA.id) && state(markB)!!.pieces.keys == setOf(eB.id),
        "couple watch: the watch keeps each vault's piece under that vault (${t.watch.store.all().map { it.mark to it.pieces.keys }})")
    check(eventually { t.phone.connect(); t.phone.connected != null }, "couple watch: one session serves both")
    // Unlocked in turn, as switching vaults does: each vault's pieces go out and are kept for it alone.
    p.homes.bringToFront(0); t.phone.sendPieces(sA)
    p.homes.bringToFront(1); t.phone.sendPieces(sB)
    Thread.sleep(500)
    check(h0.vaults.mainRoster()!!.cosignCodes.values.toSet() == setOf(eA.id) && h1.vaults.mainRoster()!!.cosignCodes.values.toSet() == setOf(eB.id),
        "couple watch: this phone's own pieces are noted beside each vault's own roster (${h0.vaults.mainRoster()!!.cosignCodes.values} / ${h1.vaults.mainRoster()!!.cosignCodes.values})")
    check(state(markA)!!.pieces.keys == setOf(eA.id) && state(markB)!!.pieces.keys == setOf(eB.id),
        "couple watch: after both went out the watch still has alpha's piece for alpha and beta's for beta (${t.watch.store.all().map { it.mark to it.pieces.keys }})")
    val mineA = sA.codePieces(sA.contents.entries).first { it.host == "bank.example" }.totp!!
    val mineB = sB.codePieces(sB.contents.entries).first { it.host == "bank.example" }.totp!!
    val codeA = t.phone.code(mineA)?.secret; val codeB = t.phone.code(mineB)?.secret
    check(t.phone.canGive(mineA) != null && t.phone.canGive(mineB) != null && codeA == secA && codeB == secB,
        "couple watch: a locked Get's piece of each vault is joined with the watch's piece of the same vault (${codeA == secA} ${codeB == secB})")
    // An owner from before marks asks with no mark, and the watch holds two vaults: the one vault that keeps the entry answers.
    t.phone.marks = false
    val oldA = t.phone.code(mineA)?.secret; val oldB = t.phone.code(mineB)?.secret
    t.phone.marks = true
    check(oldA == secA && oldB == secB,
        "couple watch: a code asked with no mark, of a watch with two vaults, is answered by the one vault that keeps that entry (${oldA == secA} ${oldB == secB})")
    sA.lock(); sB.lock()
    fun unlock(h: Home, name: String): VaultSession? {
        p.biometrics()
        val at = h.vaults.locate(name)
        val helped = t.phone.unlock(at.slot.state!!, h.vaults)
        return helped?.let { h.vaults.openWithPartial(at, it.partial, it.cosigner.id) } ?: run { at.close(); null }
    }
    // Home 1 is in front; alpha is unlocked from home 0 all the same, and beta from home 1.
    val openA = unlock(h0, "wrist-a"); val openB = unlock(h1, "wrist-b")
    check(openA != null && !openA.isDecoy && openA.entry(eA.id)?.password == "pw-A" && openA.entry(eB.id) == null &&
        openB != null && !openB.isDecoy && openB.entry(eB.id)?.password == "pw-B" && openB.entry(eA.id) == null,
        "couple watch: the watch opens each vault with that vault's own share")
    openA?.lock(); openB?.lock()
    // The mark of an unlock names the home, never the vault being opened in it (a decoy's would tell the watch which it is).
    val atB = h1.vaults.locate("wrist-b")
    p.biometrics()
    t.phone.unlock(atB.slot.state!!, h0.vaults)
    atB.close()
    check(t.phone.unlockMarked == vaultMark(h0.vaults.homeVault()!!) && t.phone.unlockMarked != markB,
        "couple watch: cosign_unlock carries the home's own vault's mark, whatever is being opened in it")
    // An unlock that asks alpha's challenge and names beta is not what it says: refused. An empty mark is no mark.
    t.phone.unlockAs = markB
    check(unlock(h0, "wrist-a") == null, "couple watch: an unlock whose mark is another vault's here is refused")
    t.phone.unlockAs = ""
    check(unlock(h0, "wrist-a")?.also { it.lock() } != null, "couple watch: an empty mark is no mark")
    t.phone.unlockAs = null
    // The watch stops helping alpha: beta's record of it stays.
    // (Said as a list of marks alone, as a watch that knew the vault by more than one says it.)
    t.watch.leftFields = { mapOf("marks" to listOf("00".repeat(8), it)) }
    t.watch.stop(t.watch.store.all().first { it.mark == markA }.vaultKey)
    t.watch.leftFields = null
    check(eventually { live(h0).isEmpty() } && run { Thread.sleep(500); live(h1).size == 1 } && t.watch.store.all().map { it.mark } == listOf(markB),
        "couple watch: it leaves alpha by its own choice; it is still beta's co-signer (${live(h0).size} ${live(h1).size})")
    check(eventually { t.phone.connect(); t.phone.connected != null } && t.phone.code(mineB)?.secret == secB && t.phone.code(mineA) == null && t.phone.canGive(mineA) == null,
        "couple watch: beta's code still comes with its piece; alpha's is not asked of it")
    // The one vault left on the watch, as one enrolled before marks: the first mark it hears is bound to it, and answered.
    t.watch.store.all().single().let { t.watch.store.save(it.with(it.pieces, null)) }
    check(t.watch.store.all().single().mark == null, "couple watch: (the watch's one vault has no mark, as before marks)")
    val bound = t.phone.code(mineB)?.secret
    check(bound == secB && t.watch.store.all().single().mark == markB,
        "couple watch: a mark not heard before, with one vault enrolled before marks: bound to it and answered (${bound == secB}, bound ${t.watch.store.all().single().mark == markB})")
    t.stop()
}
