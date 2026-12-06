// A device far behind (a new device's first unlock): the records still to
// come are counted from the other side's summary first, then count up as the
// delta parts arrive, and the progress goes once all have come.
import com.vulti.engine.*
import java.util.concurrent.CopyOnWriteArrayList

fun fetchTest(net: LocalNet) {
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
    u.link.listeners.add(object : LinkListener {
        override fun onFetch(peerName: String, fetch: Link.Fetch?) { seen.add(fetch) }
        override fun onMoving(peerName: String, moving: Boolean) { movedB.add(moving) }
    })
    linked.link.listeners.add(object : LinkListener {
        override fun onMoving(peerName: String, moving: Boolean) { movedA.add(moving) }
    })
    a.link = linked.link
    linked.link.start()
    u.link.start()
    check(eventually { b.entries().count { it.host.startsWith("site") } == 120 }, "fetch: B gets all of them")
    check(eventually { seen.lastOrNull() == null && seen.isNotEmpty() && u.link.fetch == null }, "fetch: and the progress goes once all have come")
    val steps = seen.filterNotNull()
    println("      progress: ${steps.joinToString(" ") { "${it.have}/${it.total}" }}")
    check(steps.firstOrNull()?.let { it.have == 0 && it.total >= 120 } == true, "fetch: first the count of records to come, none yet")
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
