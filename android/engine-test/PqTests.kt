// Post-quantum device identities (docs/PQ-HYBRID.md 4): a device's own
// identity is its P-256 key and its ML-DSA-65 key (2017 bytes); devices pin
// each other's whole identity, and a device without its ML-DSA key links
// with no one.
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

    // Without its ML-DSA key, P-256 alone is not enough: the device is refused.
    run {
        val seed = g.identity.seed
        g.identity.seed = null
        g.qrs.clear()
        val hq = g.host("pq")
        val got = h.scan(g.qrs.next()).next()
        g.engine.cancel()
        val hosted = hq.next()
        check(got is Outcome.Failed && hosted !is Outcome.Unlocked, "pq: a device without its ML-DSA key is refused ($hosted / $got)")
        g.identity.seed = seed
        h.lock(); g.lock()
    }

    // Refreshing a device's key: g keeps its P-256 key, its ML-DSA key is new (the 2026-12-20 incident).
    run {
        val oldPin = ownIdentity(g.identity)
        g.identity.seed = newPqIdentitySeed()
        val newPin = ownIdentity(g.identity)
        val gId = g.stored("pq")!!.deviceId
        // Cancel on h's "<g> will refresh its key": nothing is written.
        h.refreshAnswer = false
        g.qrs.clear()
        val hq0 = g.host("pq")
        val no = h.scan(g.qrs.next()).next()
        g.engine.cancel(); hq0.next()
        check(h.refreshAsked.poll() != null && no !is Outcome.Unlocked && h.stored("pq")!!.roster[gId]!!.contentEquals(oldPin),
            "pq refresh: Cancel on the scanning device writes nothing ($no)")
        h.lock(); g.lock()
        // Continue: g hosts, h scans; both open, both hold g's new pin.
        h.refreshAnswer = true
        g.qrs.clear()
        val hq = g.host("pq")
        val got = h.scan(g.qrs.next()).next()
        val hosted = hq.next()
        check(h.refreshAsked.poll() == g.name && hosted is Outcome.Unlocked && got is Outcome.Unlocked,
            "pq refresh: the scanning device says the host will refresh its key; both unlock after Continue ($hosted / $got)")
        check(h.stored("pq")!!.roster[gId]!!.contentEquals(newPin) && g.stored("pq")!!.roster[gId]!!.contentEquals(newPin)
            && h.vaults.mainRoster()!!.roster[gId]!!.contentEquals(newPin),
            "pq refresh: both rosters (and the scanning device's main roster) hold the new pin")
        (hosted as? Outcome.Unlocked)?.let { g.adopt(it) }; (got as? Outcome.Unlocked)?.let { h.adopt(it) }
        h.lock(); g.lock()
        check(unlockBoth(h, g, "pq") && h.refreshAsked.isEmpty(), "pq refresh: then a plain unlock, nothing asked")
        h.lock(); g.lock()
        // The other way round: g (changed) scans i, which still has the old pin; i takes it without a question.
        check(unlockBoth(i, g, "pq") && i.stored("pq")!!.roster[gId]!!.contentEquals(newPin) && g.refreshAsked.isEmpty(),
            "pq refresh: a device hosting pins the scanning device's new key once its share opened the vault")
        i.lock(); g.lock()
    }
}
