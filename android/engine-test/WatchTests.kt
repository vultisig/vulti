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
    /** Set: each message waits here before it arrives. */
    @Volatile var hold: java.util.concurrent.CountDownLatch? = null
    override fun send(message: ByteArray) {
        check(message.size <= maxMessage) { "message too large" }
        val to = peer ?: throw java.io.IOException("not reachable")
        // Kind 4, a stream's data: offers still go.
        if (message[0].toInt() == 4) hold?.await()
        if (lose > 0 && --lose == 0) return
        to.received(message)
    }
}

/** A watch paired with [phone]: the watch app's engine, answering Yes as [name]. */
private class TestWatch(phone: Device, val name: String = "Al's watch") {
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
    val phone = CosignPhone(phoneLink, { phone.identity }, phone.vaults, radio, { phone.name })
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
