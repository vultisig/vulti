// A device far behind (a new device's first unlock): the records still to
// come are counted from the other side's summary first, then count up as the
// delta parts arrive, and the progress goes once all have come.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.CopyOnWriteArrayList

/** "Two queues" (APP-PROTOCOL.md): what a person waits on goes before sync, one frame at a time. */
fun queuesTest() {
    /** Each frame leaves only when [leave] lets one go. */
    class Held : Transport {
        val leave = java.util.concurrent.Semaphore(0)
        val frames = java.util.Collections.synchronizedList(ArrayList<ByteArray>())
        @Volatile var waiting = 0
        override val input = object : java.io.InputStream() {
            override fun read(): Int { Thread.sleep(600_000); return -1 }
        }
        override val output = object : java.io.OutputStream() {
            private val buf = java.io.ByteArrayOutputStream()
            override fun write(b: Int) { buf.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { buf.write(b, off, len) }
            override fun flush() {
                if (buf.size() == 0) return
                val f = buf.toByteArray(); buf.reset()
                waiting++
                leave.acquire()
                waiting--
                frames.add(f)
            }
        }
        override fun setReadTimeout(ms: Int) {}
        override fun shutdownOutput() {}
        override fun close() {}
    }
    val initiator = SessionInitiator(SessionPurpose.SYNC, SoftwareIdentity())
    val responder = SessionResponder(initiator.qr(), SoftwareIdentity(), null)
    val done = initiator.finish(responder.response(), null)
    val reading = responder.complete(done.finishMessage)
    val t = Held()
    val conn = FrameConnection(t)
    conn.peerReadsRaw = true
    val ch = Channel(conn, done.session, java.util.concurrent.LinkedBlockingQueue())
    val order = listOf("inbox", "log_summary", "activity", "code_piece", "records", "scan_ask")
    val threads = ArrayList<Thread>()
    for ((i, type) in order.withIndex()) {
        threads.add(kotlin.concurrent.thread { ch.send(mapOf("t" to type, "n" to i)) })
        // Each sender is waiting (the first one inside the write) before the next starts.
        check(eventually { if (i == 0) t.waiting == 1 else threads[i].state == Thread.State.WAITING }, "queues: sender $i waits")
    }
    check(t.waiting == 1 && t.frames.isEmpty(), "queues: one frame is with the network at a time")
    repeat(order.size) { t.leave.release(); Thread.sleep(150) }
    threads.forEach { it.join(5_000) }
    // Opened in the order they left: seal order is still send order.
    val left = t.frames.map { f -> RawFrames.parse(reading.open(f.copyOfRange(4, f.size)))["t"] as? String }
    check(left.first() == "inbox" && left.subList(1, 3).toSet() == setOf("code_piece", "scan_ask")
        && left.subList(3, 6).toSet() == setOf("log_summary", "activity", "records"),
        "queues: a code's piece and an ask to scan go before every sync message that waits: $left")
}

fun fetchTest(net: LocalNet) {
    queuesTest()
    check(Link.recordIds("""{"records":["a","b","c"],"retired":["d"]}""".toByteArray()) == setOf("a", "b", "c"),
        "fetch: a summary's record ids, not its retired ones")
    val hub = net.hub("Fetch Mac")
    val a = Device("Fetch A", net)
    val b = Device("Fetch B", net)
    check(setupVault(hub, a, b, "fetch") && unlockBoth(a, b, "fetch"), "fetch: a vault on two phones, unlocked")
    b.lock()
    check(eventually { a.link?.linked != true }, "fetch: B locked")
    // A saves 120 logins with long notes (more than one delta part) while B is away.
    val notes = "n".repeat(6000)
    repeat(120) { a.vault!!.add("site$it.example", "u$it", "p$it", notes) }
    // And changes each once: 120 retirements, a signed batch each, which go first in the delta (more than one part of them alone).
    a.entries().filter { it.host.startsWith("site") }.forEach { a.vault!!.edit(it, it.host, it.username, "q", it.notes, it.quick) }
    check(Link.retiredIds(a.vault!!.summary()).size >= 120, "fetch: each change retired a record")

    a.qrs.clear()
    val h = a.async { it.hostLink(a.vault!!) }
    val g = b.scan(a.qrs.next())
    val linked = h.next() as? Outcome.Linked
    val u = g.next() as? Outcome.Unlocked
    check(linked != null && u != null, "fetch: B scans A's code and opens")
    if (linked == null || u == null) return
    val seen = CopyOnWriteArrayList<Link.Fetch?>()
    // Data moving (the phones keep the screen on meanwhile): told on each side, either way.
    val movedB = CopyOnWriteArrayList<Boolean>()
    val movedA = CopyOnWriteArrayList<Boolean>()
    b.vault = u.vault; b.link = u.link
    var early = false
    u.link.listeners.add(object : LinkListener {
        override fun onFetch(peerName: String, fetch: Link.Fetch?) {
            seen.add(fetch)
            if ((fetch?.have ?: 0) > 0 && b.entries().none { it.host.startsWith("site") }) early = true
        }
        override fun onMoving(peerName: String, moving: Boolean) { movedB.add(moving) }
    })
    linked.link.listeners.add(object : LinkListener {
        override fun onMoving(peerName: String, moving: Boolean) { movedA.add(moving) }
    })
    a.link = linked.link
    linked.link.start()
    // A change before B has said what it holds: in the one answer, and never everything twice.
    a.vault!!.add("early.example", "e", "e", "")
    Thread.sleep(300)
    u.link.start()
    check(eventually { b.entries().count { it.host.startsWith("site") } == 120 }, "fetch: B gets all of them")
    check(eventually { seen.lastOrNull() == null && seen.isNotEmpty() && u.link.fetch == null }, "fetch: and the progress goes once all have come")
    val steps = seen.filterNotNull()
    println("      progress: ${steps.joinToString(" ") { "${it.have}/${it.total}" }}")
    check(steps.firstOrNull()?.let { it.have == 0 && it.total >= 240 } == true, "fetch: first the count of changes to come (records and retirements), none yet")
    // The retirements are one merged batch now (sync.rs MERGE_BATCHES): they come with the first part, and count.
    check(steps.getOrNull(1)?.let { it.have >= 120 } == true || early, "fetch: the retirements count as they come, with the first part")
    check(steps.count { it.have == 0 } == 1 && b.entries().any { it.host == "early.example" }, "fetch: once, with a change made as the link opened")
    check(steps.size >= 2 && steps.zipWithNext().all { (x, y) -> x.have < y.have && x.total == y.total }, "fetch: then it counts up, part by part")
    check(linked.link.fetch == null, "fetch: A, with everything, shows none")
    check(movedB.firstOrNull() == true && movedA.firstOrNull() == true, "fetch: both sides are told data is moving")
    check(eventually { !u.link.moving && !linked.link.moving && movedB.last() == false && movedA.last() == false },
        "fetch: and that it stopped, once quiet")

    // An ordinary sync, a few records behind: no progress.
    seen.clear()
    repeat(3) { a.vault!!.add("few$it.example", "f", "f", "") }
    check(eventually { b.entries().count { it.host.startsWith("few") } == 3 }, "fetch: a few records sync")
    check(seen.isEmpty(), "fetch: with no progress shown for so few")
    a.lock(); b.lock()
}
