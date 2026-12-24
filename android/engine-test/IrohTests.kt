// iroh beside tailcat (APP-PROTOCOL.md "Over iroh"): one address for the
// two, a dial that goes both ways at once, and an app without iroh carrying
// on as before. As in TailcatTests.kt every device is on a local network of
// its own, so every connection went through one of the two. Needs
// libtailcat (scripts/build-tailcat.sh host), libvulti_net
// (scripts/build-vulti-net.sh host) and the internet. Run alone:
// `android/engine-test/run.sh iroh`.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.util.concurrent.CopyOnWriteArrayList

fun irohTest() {
    // ---- one address for both (no library needed) ----
    // A CBOR map of one pair ("p": 1), as a tailcat address is a map with text keys.
    val plain = "tc" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(byteArrayOf(0xA1.toByte(), 0x61, 0x70, 0x01))
    val vn1 = "vn" + "ab".repeat(32) + ",https://relay.example./"
    val joined = Iroh.join(plain, vn1)
    check(joined != null && joined != plain && joined.startsWith("tc") && Tailcat.parse(joined) == joined && Iroh.split(joined) == (plain to vn1),
        "iroh: the iroh address goes inside the tailcat one and comes out again")
    check(Iroh.split(plain) == (plain to null) && Iroh.split(vn1) == (null to vn1) && Iroh.split("nope") == (null to null) &&
        Iroh.join(plain, null) == plain && Iroh.join(null, vn1) == vn1 && Iroh.join(plain, "nope") == plain,
        "iroh: an address with one of the two is that one")
    val vn2 = "vnother,https://relay.example./"
    check(Iroh.split(Iroh.join(joined, vn2)!!) == (plain to vn2), "iroh: joining again replaces the iroh address inside")
    check(Iroh.join(plain, "vn" + "x".repeat(600)) == plain, "iroh: an address too long to join is left out")

    check(Tailcat.available && Iroh.available, "iroh: libtailcat and libvulti_net load")
    if (!Tailcat.available || !Iroh.available) return
    Tailnet.testAddresses = emptyList()
    NetTrial.reset()
    val cfg = EngineConfig(helloTimeoutMs = 15_000, pingMs = 1_000, deadMs = 10_000, bindAddress = java.net.InetAddress.getLoopbackAddress(),
        autoYieldMs = 300, autoRetryMs = 500, tailcat = true, autoDialMs = 3_000)

    // A device's node reads the switch when it is made.
    fun device(name: String, iroh: Boolean): Device {
        Iroh.off = !iroh
        return Device(name, LocalNet(), config = cfg).also { it.vaults.tailcat(); Iroh.off = true }
    }
    fun full(d: Device): String? {
        d.vaults.tailcat()!!.address(waitMs = 30_000)
        eventually(20_000) { Iroh.split(d.vaults.tailcat()!!.address() ?: "").second != null }
        return d.vaults.tailcat()!!.address()
    }

    val a = device("Vn A", iroh = true)
    val b = device("Vn B", iroh = true)
    val old = device("Vn Old", iroh = false)
    val nodeA = a.vaults.tailcat()!!
    val nodeB = b.vaults.tailcat()!!

    // ---- the address ----
    val held = CopyOnWriteArrayList<FrameConnection>()
    val serving = nodeA.serve(Tailcat.QR_PORT) { held.add(it) }
    val t0 = System.currentTimeMillis()
    val addrA = full(a)
    val (tcA, vnA) = Iroh.split(addrA ?: "")
    check(addrA != null && addrA.startsWith("tc") && addrA.length <= 600 && Tailcat.parse(addrA) == addrA &&
        tcA?.startsWith("tc") == true && vnA?.startsWith("vn") == true && Iroh.split(tcA).second == null,
        "iroh: a device's address is a tailcat address with its iroh one inside (${addrA?.length} characters, ${System.currentTimeMillis() - t0} ms)")
    check(a.store.tailcat?.let { Json.parseObject(String(it)).keys } == setOf("v", "private_key", "preshared_key", "address", "at", "iroh_key"),
        "iroh: its iroh key is kept with its tailcat identity, in the device's own files")
    val addrOld = old.vaults.tailcat()!!.address(waitMs = 30_000)
    check(addrOld != null && Iroh.split(addrOld) == (addrOld to null) &&
        old.store.tailcat?.let { Json.parseObject(String(it)).keys } == setOf("v", "private_key", "preshared_key", "address", "at"),
        "iroh: with the switch off a device has a tailcat address alone, and no iroh key")
    if (addrA == null || tcA == null || vnA == null) { serving.close(); return }

    // ---- an app without iroh ----
    val viaOld = old.vaults.tailcat()!!.dial(addrA, Tailcat.QR_PORT, 25_000)
    check(viaOld != null && !viaOld.viaIroh && viaOld.wayName == "tailcat",
        "iroh: tailcat itself dials the joined address (it passes over what it does not know)")
    viaOld?.close()

    // ---- both at once ----
    val t1 = System.currentTimeMillis()
    val raced = nodeB.dial(addrA, Tailcat.QR_PORT, 25_000)
    check(raced != null, "iroh: with both up a dial connects, over ${raced?.wayName} in ${System.currentTimeMillis() - t1} ms")
    raced?.close()
    fun total() = NetTrial.Way.values().sumOf { w -> NetTrial.Outcome.values().sumOf { NetTrial.counted(w, it) } }
    check(eventually(Iroh.RACE_GRACE_MS + 3_000) { total() == 2 } &&
        NetTrial.counted(NetTrial.Way.IROH, NetTrial.Outcome.FIRST) + NetTrial.counted(NetTrial.Way.TAILCAT, NetTrial.Outcome.FIRST) == 1,
        "iroh: the count has one first and what became of the other (${NetTrial.line(NetTrial.Way.IROH)}; ${NetTrial.line(NetTrial.Way.TAILCAT)})")

    // A device that has gone: nobody listens at either of its addresses.
    val gone = device("Vn Gone", iroh = true)
    val (deadTc, deadVn) = Iroh.split(full(gone) ?: "")
    gone.vaults.tailcat()!!.stop()
    check(deadTc != null && deadVn != null, "iroh: (a second device started, for addresses nobody listens at)")
    if (deadTc != null && deadVn != null) {
        val t2 = System.currentTimeMillis()
        val irohWins = nodeB.dial(Iroh.join(deadTc, vnA)!!, Tailcat.QR_PORT, 25_000)
        check(irohWins?.viaIroh == true, "iroh: tailcat down, the dial gets through over iroh (${System.currentTimeMillis() - t2} ms)")
        irohWins?.close()
        // The loser is counted when it fails or when the grace ends, whichever is first.
        fun lost(w: NetTrial.Way) = NetTrial.counted(w, NetTrial.Outcome.FAILED) + NetTrial.counted(w, NetTrial.Outcome.LATE)
        check(eventually(Iroh.RACE_GRACE_MS + 3_000) { lost(NetTrial.Way.TAILCAT) == 1 } && lost(NetTrial.Way.IROH) == 0,
            "iroh: and tailcat is counted as failed or too slow (${NetTrial.line(NetTrial.Way.TAILCAT)})")
        val t3 = System.currentTimeMillis()
        val tailcatWins = nodeB.dial(Iroh.join(tcA, deadVn)!!, Tailcat.QR_PORT, 25_000)
        check(tailcatWins != null && !tailcatWins.viaIroh, "iroh: iroh down, the dial gets through over tailcat (${System.currentTimeMillis() - t3} ms)")
        tailcatWins?.close()
        check(eventually(Iroh.RACE_GRACE_MS + 3_000) { lost(NetTrial.Way.IROH) == 1 },
            "iroh: and iroh is counted as failed or too slow (${NetTrial.line(NetTrial.Way.IROH)})")
        val before = NetTrial.line(NetTrial.Way.IROH) + NetTrial.line(NetTrial.Way.TAILCAT)
        check(nodeB.dial(Iroh.join(deadTc, deadVn)!!, Tailcat.QR_PORT, 6_000) == null, "iroh: both down, the dial fails")
        check(NetTrial.line(NetTrial.Way.IROH) + NetTrial.line(NetTrial.Way.TAILCAT) == before, "iroh: and nothing is counted, the device is away")
    }
    // ---- a last message, then closed at once (as `share_done`) ----
    if (deadTc != null) {
        var arrived = 0
        repeat(5) { n ->
            val before = held.size
            val c = nodeB.dial(Iroh.join(deadTc, vnA)!!, Tailcat.QR_PORT, 25_000) ?: return@repeat
            c.send(mapOf("t" to "last", "n" to n, "pad" to "x".repeat(200_000)))
            c.closeSent()
            eventually(5_000) { held.size > before }
            if (try { held.last().receive()["t"] == "last" } catch (e: Exception) { false }) arrived++
        }
        check(arrived == 5, "iroh: a last message arrives though its sender closes at once ($arrived of 5)")
    }
    serving.close()
    held.forEach { it.close() }

    // ---- the engine over the two: setup, unlock, sync ----
    val addrB = full(b)
    a.setupQrs.clear()
    val outA = a.async { a.biometrics(); it.hostSetup(a.vaults.locate("vn"), 2) }
    val (_, qr1) = a.setupQrs.next()
    check(splitQr(qr1).tailcat == a.vaults.tailcat()!!.address() && Iroh.split(readScan(qr1).tailcat).second != null,
        "iroh: a pair QR carries the joined address")
    val t4 = System.currentTimeMillis()
    val outB = b.scan(qr1)
    val oA = outA.next(); val oB = outB.next()
    val hosted = oA as? Outcome.SetupHosted
    check(hosted != null && oB is Outcome.SetupDone, "iroh: a setup with nothing on the local network (${System.currentTimeMillis() - t4} ms; $oA / $oB)")
    hosted?.vault?.lock()
    (oB as? Outcome.SetupDone)?.vault?.lock()
    if (hosted == null) return
    check(a.stored("vn")!!.tcs[2] == addrB && Iroh.split(b.stored("vn")!!.tcs[1] ?: "").second != null,
        "iroh: each keeps the other's joined address, as it keeps a tailcat address")
    a.biometrics()
    a.qrs.clear()
    val h = a.host("vn")
    val unlockQr = a.qrs.next()
    b.biometrics()
    val t5 = System.currentTimeMillis()
    val g = b.scan(unlockQr)
    val oh = h.next(); val og = g.next()
    check(a.adopt(oh) && b.adopt(og), "iroh: unlock, both unlocked and linked (${System.currentTimeMillis() - t5} ms; $oh / $og)")
    if (a.vault == null || b.vault == null) return
    check(a.link?.way in setOf("iroh", "tailcat") && b.link?.way == a.link?.way, "iroh: both ends are carried by ${a.link?.way}")
    check(a.link?.route in setOf("direct", "relay") && b.link?.route in setOf("direct", "relay"),
        "iroh: the link says how it goes, never which of the two carries it: (${a.link?.route}) / (${b.link?.route})")
    if (a.link?.way == "iroh") check(eventually(12_000) { a.link?.route == "direct" && b.link?.route == "direct" },
        "iroh: on one network the link goes direct, and both ends say so: (${a.link?.route}) / (${b.link?.route})")
    val e1 = a.vault!!.add("both.example", "u", "thr0ugh", "")
    check(eventually(20_000) { b.entry(e1.id)?.password == "thr0ugh" }, "iroh: the link syncs")
    println("      " + NetTrial.line(NetTrial.Way.IROH) + "; " + NetTrial.line(NetTrial.Way.TAILCAT))
}
