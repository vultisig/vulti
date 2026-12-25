// Showing the unlock code again from an open vault (APP-UI.md "Link status").
import com.vulti.engine.*

/** A phone stays unlocked after its partner locks, shows its code again, and the partner scans it to open and link. */
fun linkAgainTest(net: LocalNet) {
    val hub = net.hub("Link Mac")
    val a = Device("Open A", net)
    val b = Device("Locked B", net)
    check(setupVault(hub, a, b, "again") && unlockBoth(a, b, "again"), "link again: a vault on two phones, unlocked")
    val e = a.vault!!.add("again.example", "ann", "pw-1", "")
    check(eventually { b.entry(e.id) != null }, "link again: the two are in sync")
    b.lock()
    check(eventually { a.link?.linked != true }, "link again: B locked; A, still open, is not linked")
    a.vault!!.add("later.example", "ann", "pw-2", "")

    a.qrs.clear()
    val h = a.async { it.hostLink(a.vault!!) }
    val qr = a.qrs.next()
    val g = b.scan(qr)
    val ho = h.next()
    val go = g.next()
    val linked = ho as? Outcome.Linked
    check(linked != null && go is Outcome.Unlocked && a.vault != null && !a.vault!!.isLocked,
        "link again: A shows its code from the open vault; B scans it and opens ($ho / $go)")
    if (linked == null || !b.adopt(go)) return
    a.link = linked.link
    linked.link.start()
    check(eventually { linked.link.linked && b.link?.linked == true }, "link again: the two are linked")
    check(eventually { b.entries().any { it.host == "later.example" } }, "link again: and B gets what A saved meanwhile")

    // The code is shown while the last link is still ending: its end must not stop the new code being found.
    a.qrs.clear()
    val h2 = a.async { it.hostLink(a.vault!!) }
    val qr2 = a.qrs.next()
    b.lock()
    check(eventually { !linked.link.linked }, "link again: B locks while A shows a new code")
    Thread.sleep(1_000) // the old link has finished ending
    val g2 = b.scan(qr2)
    val ho2 = h2.poll(10, java.util.concurrent.TimeUnit.SECONDS)
    val go2 = g2.poll(10, java.util.concurrent.TimeUnit.SECONDS)
    check(ho2 is Outcome.Linked && go2 is Outcome.Unlocked, "link again: B finds the new code though the old link ended after it was shown ($ho2 / $go2)")
    (ho2 as? Outcome.Linked)?.link?.bye(); (go2 as? Outcome.Unlocked)?.let { it.link.bye(); it.vault.lock() }
    if (ho2 == null) a.engine.cancel()
    a.lock(); b.lock()
}
