// Post-quantum device identities (docs/PQ-HYBRID.md step 3): a device's own
// identity is its P-256 key and its ML-DSA-65 key (2017 bytes); devices set
// up fresh pin each other's whole identity; a 65-byte pin from before is
// upgraded at the next linked session.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

fun pqIdentityTest(net: LocalNet) {
    // ---- a fresh device ----
    val g = Device("Pixel Q1", net); val h = Device("Pixel Q2", net); val i = Device("Pixel Q3", net)
    val own = ownIdentity(g.identity)
    check(own.size == Pins.FULL_LEN && Pins.same(own, g.identity.publicKey()) && own.contentEquals(ownIdentity(g.identity)),
        "pq: a fresh device's own identity is 2017 bytes, its P-256 key first, the same each time (${own.size})")

    // ---- three fresh devices set up a vault ----
    run {
        val (oG, outs) = phoneSetup(g, listOf(h, i), "pq")
        val hosted = oG as? Outcome.SetupHosted
        hosted?.vault?.lock()
        outs.forEach { (it as? Outcome.SetupDone)?.vault?.lock() }
        val want = mapOf(1 to ownIdentity(g.identity), 2 to ownIdentity(h.identity), 3 to ownIdentity(i.identity))
        val rosters = listOf(g, h, i).map { it.stored("pq")?.roster }
        val kept = listOf(g, h, i).map { it.vaults.mainRoster()?.roster }
        check(hosted != null && (rosters + kept).all { it != null && sameRoster(it, want) } && want.values.all { it.size == Pins.FULL_LEN },
            "pq: devices set up fresh pin each other's 2017-byte identities (slot and main roster) ($oG / $outs)")
        check(unlockBoth(h, g, "pq"), "pq: devices set up fresh unlock together, both signatures checked")
        h.lock(); g.lock()
    }

    // ---- devices from before step 3: 65-byte pins, then one gets its ML-DSA key ----
    val x = Device("Pixel L1", net, pq = false); val y = Device("Pixel L2", net, pq = false); val z = Device("Pixel L3", net, pq = false)
    run {
        val (oX, outs) = phoneSetup(x, listOf(y, z), "legacy")
        (oX as? Outcome.SetupHosted)?.vault?.lock()
        outs.forEach { (it as? Outcome.SetupDone)?.vault?.lock() }
        val rosters = listOf(x, y, z).map { it.stored("legacy")?.roster }
        check(oX is Outcome.SetupHosted && rosters.all { r -> r != null && r.size == 3 && r.values.all { it.size == Pins.EC_LEN } },
            "pq: devices with no ML-DSA key set up a vault with 65-byte pins ($oX / $outs)")
    }
    // The app update: x and y get their ML-DSA keys (both sides of a version 3 handshake need one); z not yet.
    x.identity.seed = newPqIdentitySeed()
    y.identity.seed = newPqIdentitySeed()
    val xFull = ownIdentity(x.identity)
    val yFull = ownIdentity(y.identity)
    run {
        check(xFull.size == Pins.FULL_LEN && y.stored("legacy")!!.roster.getValue(1).size == Pins.EC_LEN && x.stored("legacy")!!.roster.getValue(2).size == Pins.EC_LEN,
            "pq: after the update each device has an ML-DSA key; each still pins the other by 65 bytes")
        check(unlockBoth(x, y, "legacy"), "pq: devices pinned by 65 bytes link once they have their ML-DSA keys")
        x.lock(); y.lock()
        val ys = y.stored("legacy")!!
        check(ys.roster.getValue(1).contentEquals(xFull) && y.decoyStored()?.roster?.get(1)?.contentEquals(xFull) == true &&
            y.vaults.mainRoster()?.roster?.get(1)?.contentEquals(xFull) == true && ys.roster.getValue(3).size == Pins.EC_LEN,
            "pq: a device holding a 65-byte pin for a peer links and upgrades it to 2017 bytes (slot, decoy slot, main roster; the third device untouched)")
        val xs = x.stored("legacy")!!
        check(xs.roster.getValue(2).contentEquals(yFull) && xs.roster.getValue(1).contentEquals(xFull) && ys.roster.getValue(2).contentEquals(yFull) &&
            x.vaults.mainRoster()?.roster?.get(1)?.contentEquals(xFull) == true,
            "pq: the host upgrades its pin of the guest too, and each device its own roster entry")
        check(unlockBoth(y, x, "legacy"), "pq: the upgraded pins link again, the other way round")
        y.lock(); x.lock()
    }
    // With a 2017-byte pin, P-256 alone is no longer enough: x without its ML-DSA key makes a
    // version 2 code, and y, which pinned x's ML-DSA key, refuses it.
    run {
        val seed = x.identity.seed
        x.identity.seed = null
        x.qrs.clear()
        val hq = x.host("legacy")
        val g = y.scan(x.qrs.next()).next()
        x.engine.cancel()
        val h = hq.next()
        check(g is Outcome.Failed && h !is Outcome.Unlocked, "pq: once pinned with its ML-DSA key, the device is refused without it ($h / $g)")
        x.identity.seed = seed
        y.lock(); x.lock()
    }
}
