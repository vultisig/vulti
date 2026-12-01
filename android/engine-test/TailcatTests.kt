// tailcat (APP-PROTOCOL.md "Over tailcat (first choice)"): devices that
// reach each other ONLY over tailcat. Each device is on a local network of its
// own (nothing it advertises is seen by the others, nothing it browses finds
// them) and has no Tailscale addresses, so every connection below went
// through the tunnel. Needs libtailcat (scripts/build-tailcat.sh host) on
// jna.library.path and the internet (relay bootstrap). Run alone:
// `android/engine-test/run.sh tailcat`.
import com.vulti.engine.*
import uniffi.vulti_ffi.*

fun tailcatTest() {
    check(Tailcat.available, "tailcat: libtailcat loads (ABI 1)")
    if (!Tailcat.available) return
    Tailnet.testAddresses = emptyList()

    // ---- what a device accepts as an address ----
    check(Tailcat.parse("tcABC") == "tcABC" && Tailcat.parse("ab") == null && Tailcat.parse("") == null && Tailcat.parse(7) == null &&
        Tailcat.parse("tc" + "x".repeat(598)) != null && Tailcat.parse("tc" + "x".repeat(599)) == null &&
        Tailcat.parseAll(mapOf("1" to "tc1", "2" to "nope", "4" to "tc4", "x" to "tc5")) == mapOf(1 to "tc1"),
        "tailcat: a received address is a string of 1 to 600 characters starting tc; tcs keeps ids 1 to 3")

    val cfg = EngineConfig(helloTimeoutMs = 15_000, pingMs = 1_000, deadMs = 10_000, bindAddress = java.net.InetAddress.getLoopbackAddress(),
        autoYieldMs = 300, autoRetryMs = 500, tailcat = true, autoDialMs = 3_000)
    val a = Device("Tc A", LocalNet(), config = cfg)
    val b = Device("Tc B", LocalNet(), config = cfg)
    val c = Device("Tc C", LocalNet(), config = cfg)

    // ---- identity: one per device, kept in its own files, never in a vault ----
    val t0 = System.currentTimeMillis()
    val addrs = listOf(a, b, c).map { it.vaults.tailcat()!!.address(waitMs = 30_000) }
    val (tcA, tcB, tcC) = addrs
    check(addrs.all { it != null && it.startsWith("tc") } && addrs.toSet().size == 3,
        "tailcat: each device's server starts and has an address of its own (${System.currentTimeMillis() - t0} ms)")
    check(listOf(a, b, c).all { d -> d.store.tailcat?.let { Json.parseObject(String(it)).keys } == setOf("v", "private_key", "preshared_key", "address") },
        "tailcat: the identity (private and pre-shared key) and the address are kept in the device's own files")

    // ---- setup over tailcat: the address in the pair QR, then the dial ----
    a.setupQrs.clear()
    val outA = a.async { a.biometrics(); it.hostSetup(a.vaults.locate("tc"), 3) }
    val (_, qr1) = a.setupQrs.next()
    check(splitQr(qr1).tailcat == tcA && readScan(qr1).tailcat == tcA && readScan(qr1).purpose == SessionPurpose.PAIR,
        "tailcat: a pair QR is qrWithTailcat with the host's address; splitQr and readScan give it back")
    val t1 = System.currentTimeMillis()
    val outB = b.scan(qr1)
    val (_, qr2) = a.setupQrs.next()
    val joinMs = System.currentTimeMillis() - t1
    val outC = c.scan(qr2)
    val oA = outA.next(); val oB = outB.next(); val oC = outC.next()
    val hosted = oA as? Outcome.SetupHosted
    check(hosted != null && oB is Outcome.SetupDone && oB.deviceId == 2 && oC is Outcome.SetupDone && oC.deviceId == 3,
        "tailcat: a three-device setup with nothing on the local network (first guest joined in $joinMs ms; $oA / $oB / $oC)")
    hosted?.vault?.lock()
    (oB as? Outcome.SetupDone)?.vault?.lock()
    (oC as? Outcome.SetupDone)?.vault?.lock()
    if (hosted == null) return
    val sA = a.stored("tc")!!; val sB = b.stored("tc")!!; val sC = c.stored("tc")!!
    check(sA.tcs == mapOf(2 to tcB, 3 to tcC) && sB.tcs == mapOf(1 to tcA, 3 to tcC) && sC.tcs == mapOf(1 to tcA, 2 to tcB),
        "tailcat: every device keeps the others' addresses in the vault's slot (from confirmed, assigned and roster), never its own")
    check(listOf(a to sA, b to sB, c to sC).all { (d, s) -> d.vaults.mainRoster()?.tcs == s.tcs } &&
        Json.parseObject(String(a.store.mainRoster!!))["tcs"] is Map<*, *>,
        "tailcat: and a copy beside the roster a locked device keeps for automatic sync")

    // ---- unlock over tailcat: the QR carries the host's address, and the guest dials that ----
    // A forgets B's address: B sends it again in its partial. B forgets A's: the QR has it.
    a.biometrics()
    a.vaults.slot("tc").let { s -> s.save(s.state!!.with(tcs = s.state!!.tcs - 2)); s.close() }
    check(a.stored("tc")!!.tcs == mapOf(3 to tcC), "tailcat: (A's kept address for B removed)")
    a.qrs.clear()
    val h = a.host("tc")
    val unlockQr = a.qrs.next()
    check(splitQr(unlockQr).tailcat == tcA, "tailcat: an unlock QR carries the host's address too")
    b.biometrics()
    b.vaults.slot("tc").let { s -> s.save(s.state!!.with(tcs = s.state!!.tcs - 1)); s.close() }
    check(b.stored("tc")!!.tcs[1] == null, "tailcat: (B's kept address for A removed: only the QR has it)")
    val t2 = System.currentTimeMillis()
    val g = b.scan(unlockQr)
    val oh = h.next(); val og = g.next()
    check(a.adopt(oh) && b.adopt(og), "tailcat: unlock over tailcat only, both unlocked and linked (${System.currentTimeMillis() - t2} ms; $oh / $og)")
    if (a.vault == null || b.vault == null) return
    val e1 = a.vault!!.add("tunnel.example", "u", "thr0ugh", "")
    check(eventually(20_000) { b.entry(e1.id)?.password == "thr0ugh" }, "tailcat: the link syncs over the tunnel")
    check(a.vault!!.slot.state!!.tcs[2] == tcB, "tailcat: the host learned the guest's address again from its partial")

    // ---- automatic sync over tailcat: the QR link ends, the two unlocked devices link by themselves ----
    a.link!!.bye()
    check(eventually { !a.link!!.linked && !b.link!!.linked }, "tailcat: (the QR link ended; both stay unlocked)")
    val t3 = System.currentTimeMillis()
    a.auto.start(); b.auto.start()
    check(eventually(30_000) { a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1 },
        "tailcat: automatic sync dials the kept address on port 47824 and the two link (${System.currentTimeMillis() - t3} ms)")
    check(a.liveAutoLinks().singleOrNull()?.peerId == 2 && b.liveAutoLinks().singleOrNull()?.peerId == 1,
        "tailcat: one link per pair of devices (A: ${a.liveAutoLinks().map { it.peerId }}, B: ${b.liveAutoLinks().map { it.peerId }})")
    val e2 = b.vault!!.add("auto.example", "u", "aut0", "")
    check(eventually(20_000) { a.entry(e2.id)?.password == "aut0" }, "tailcat: the automatic link syncs")
    Thread.sleep(cfg.autoDialMs + 1_000)
    check(a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1, "tailcat: a later round of dialing opens no second link")

    // ---- a locked device: its inbox goes over the tunnel, a device package comes back ----
    c.biometrics()
    c.quick.saveLocked("locked.example", "c", "l0cked")
    c.auto.start()
    check(eventually(30_000) { c.store.devicePackage != null && c.store.inboxCount == 0 },
        "tailcat: the locked device dials the addresses it keeps beside its roster: package in, inbox out")
    check(eventually(20_000) { a.entries().any { it.host == "locked.example" } && b.entries().any { it.host == "locked.example" } },
        "tailcat: its locked save reached the unlocked devices")
    listOf(a, b, c).forEach { it.auto.stop() }
    a.lock(); b.lock()

    // ---- no library: no address, nothing dialed, everything as before ----
    Tailcat.disabled = true
    try {
        val d = Device("Tc D", LocalNet(), config = cfg)
        d.setupQrs.clear()
        val out = d.async { d.biometrics(); it.hostSetup(d.vaults.locate("plain"), 2) }
        val qr = d.setupQrs.next().second
        d.engine.cancel()
        out.next()
        check(d.vaults.tailcat() == null && splitQr(qr).tailcat == "" && d.store.tailcat == null,
            "tailcat: without the library a pair QR is qrWithVault as before, and no identity is made")
    } finally {
        Tailcat.disabled = false
    }

    // ---- the same address every run: a fresh start with the kept keys (A is done with its own) ----
    val kept = Json.parseObject(String(a.store.tailcat!!)) - "address"
    val again = MemoryStore().also { it.tailcat = Json.write(kept).toByteArray() }
    check(TailcatNode.of(again)!!.address(waitMs = 30_000) == tcA, "tailcat: the kept keys start with the same address")
    Tailnet.testAddresses = null
}
