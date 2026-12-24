// tailcat (APP-PROTOCOL.md "Over tailcat (second choice)"): devices that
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
    check(listOf(a, b, c).all { d -> d.store.tailcat?.let { Json.parseObject(String(it)).keys } == setOf("v", "private_key", "preshared_key", "address", "at") },
        "tailcat: the identity (private and pre-shared key), the address and when it was first used are kept in the device's own files")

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
    // A forgets C's address: B, which knows it, passes it on when the two link.
    a.vault!!.slot.let { s -> s.save(s.state!!.with(tcs = s.state!!.tcs - 3)) }
    check(a.vault!!.slot.state!!.tcs[3] == null, "tailcat: (A's kept address for C removed)")
    val t3 = System.currentTimeMillis()
    a.auto.start(); b.auto.start()
    check(eventually(30_000) { a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1 },
        "tailcat: automatic sync dials the kept address on port 47824 and the two link (${System.currentTimeMillis() - t3} ms)")
    check(a.liveAutoLinks().singleOrNull()?.peerId == 2 && b.liveAutoLinks().singleOrNull()?.peerId == 1,
        "tailcat: one link per pair of devices (A: ${a.liveAutoLinks().map { it.peerId }}, B: ${b.liveAutoLinks().map { it.peerId }})")
    check(eventually(20_000) { a.vault!!.slot.state!!.tcs[3] == tcC },
        "tailcat: own devices pass on the other devices' addresses they know: A learned C's from B, never having reached C")
    val e2 = b.vault!!.add("auto.example", "u", "aut0", "")
    check(eventually(20_000) { a.entry(e2.id)?.password == "aut0" }, "tailcat: the automatic link syncs")
    Thread.sleep(cfg.autoDialMs + 1_000)
    check(a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1, "tailcat: a later round of dialing opens no second link")

    // ---- a locked device: its inbox goes over the tunnel, a device package comes back ----
    c.biometrics()
    c.store.mainRoster = MainRoster.fromBytes(c.store.mainRoster!!)!!.let { it.copy(tcs = it.tcs - 2) }.toBytes()
    check(c.vaults.mainRoster()!!.tcs[2] == null, "tailcat: (locked C's kept address for B removed)")
    c.quick.saveLocked("locked.example", "c", "l0cked")
    c.auto.start()
    check(eventually(30_000) { c.store.devicePackage != null && c.store.inboxCount == 0 },
        "tailcat: the locked device dials the addresses it keeps beside its roster: package in, inbox out")
    check(eventually(20_000) { a.entries().any { it.host == "locked.example" } && b.entries().any { it.host == "locked.example" } },
        "tailcat: its locked save reached the unlocked devices")
    check(c.vaults.mainRoster()!!.tcs[2] == tcB, "tailcat: a locked device learns an address it lacked from the device it reached")

    // ---- a code shown for another device: the ask goes over the tunnel too (no local network here) ----
    a.auto.paused = true // as while A shows its code: no new automatic sessions
    val scan = a.auto.scanAsk("export", a.name)
    check(eventually(30_000) { c.scanAsks.any { it.first == scan } && b.scanAsks.any { it.first == scan } },
        "tailcat: A's scan ask reaches locked C and B over tailcat, with nothing on the local network (scan-only dial)")
    a.auto.scanAskEnd(scan)
    check(eventually(30_000) { scan in c.scanEnds }, "tailcat: and its end, the same way")
    check(c.scanAsks.count { it.first == scan } == 1, "tailcat: taken once, though sent again until taken")
    a.auto.paused = false
    listOf(a, b, c).forEach { it.auto.stop() }

    // ---- sharing with a phone on another network: the share code carries the owner's address ----
    val m = Device("Tc M", LocalNet(), config = cfg, windowMs = 14_000)
    a.vault!!.setShared(a.entry(e1.id)!!, true)
    a.qrs.clear(); a.asked.clear()
    val hq = a.hostShare()
    val shareQr = a.qrs.next()
    val shareScan = readScan(shareQr)
    check(shareScan.purpose == SessionPurpose.SHARE && shareScan.tailcat == tcA && shareScan.vaultName.isEmpty() &&
        splitQr(shareQr).vaultName == Tailcat.SHARE_NAME, "tailcat: a share code carries the owner's address, under a fixed name, not the vault's")
    val tShare = System.currentTimeMillis()
    val gq = m.shareScan(shareQr)
    check(a.asked.next() == "Tc M", "tailcat: the owner is asked about a phone that answered from another network")
    a.engine.answerShare(true)
    val ho = hq.next(); val go = gq.next()
    check(ho is Outcome.SharedWith && go is Outcome.SharedBy && m.vaults.isMember(),
        "tailcat: sharing over tailcat only (${System.currentTimeMillis() - tShare} ms; $ho / $go)")

    // ---- the share itself carries every owner device's address the host knows ----
    check(m.vaults.membership()!!.tcs == mapOf(1 to tcA, 2 to tcB, 3 to tcC),
        "tailcat: share_package gives the member every owner device's address, not only the sharing device's " +
            "(${m.vaults.membership()!!.tcs})")
    a.auto.start(); m.auto.start()
    check(eventually(30_000) { m.vaults.membership()!!.tcs == mapOf(1 to tcA, 2 to tcB, 3 to tcC) },
        "tailcat: a member still holds every owner device's address after automatic sync " +
            "(${m.vaults.membership()!!.tcs.keys})")
    // B's address changes (another relay region) and only A hears of it: the member, never in touch with B, gets it from A.
    val bLater = (m.vaults.membership()!!.tcsAt[2] ?: 0L) + 60
    a.vault!!.slot.hearTcs(mapOf(2 to "tcMovedB"), mapOf(2 to bLater))
    m.auto.stop(); m.auto.start()
    check(eventually(30_000) { m.vaults.membership()!!.tcs[2] == "tcMovedB" && m.vaults.membership()!!.tcsAt[2] == bLater },
        "tailcat: a device's newer address reaches a member through another device (gossip, newest stamp wins)")
    a.vault!!.slot.hearTcs(mapOf(2 to tcB!!), mapOf(2 to bLater - 30))
    check(a.vault!!.slot.state!!.tcs[2] == "tcMovedB", "tailcat: a stale copy of an address never undoes the newer one")
    listOf(a, m).forEach { it.auto.stop() }
    a.lock(); b.lock()

    // ---- both ways open: the local network goes first, so the link is by Wi-Fi ----
    run {
        val net = LocalNet()
        val w1 = Device("Wifi A", net, config = cfg); val w2 = Device("Wifi B", net, config = cfg)
        val (o1, outs) = phoneSetup(w1, listOf(w2), "wifi")
        (o1 as? Outcome.SetupHosted)?.vault?.lock()
        outs.forEach { (it as? Outcome.SetupDone)?.vault?.lock() }
        val t4 = System.currentTimeMillis()
        check(unlockBoth(w1, w2, "wifi") && w1.link?.route == "local" && w2.link?.route == "local",
            "tailcat: with the local network and tailcat both open, the unlock's link is local (${System.currentTimeMillis() - t4} ms; ${w1.link?.route} / ${w2.link?.route})")
        w1.lock(); w2.lock()
    }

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

/** How long an unlock with a link takes on a long vault: `android/engine-test/run.sh bench [n]`. */
fun benchTest(n: Int) {
    val net = LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) }
    val a = Device("Bench A", net); val b = Device("Bench B", net)
    val (oA, outs) = phoneSetup(a, listOf(b), "bench")
    (oA as? Outcome.SetupHosted)?.vault?.lock()
    outs.forEach { (it as? Outcome.SetupDone)?.vault?.lock() }
    check(unlockBoth(a, b, "bench"), "bench: (two devices unlocked)")
    var t = System.currentTimeMillis()
    a.vault!!.addAll((0 until n).map { login("site${it % (n * 4 / 5)}.com", "user$it", "x") })
    println("      saved on the host in ${System.currentTimeMillis() - t} ms")
    t = System.currentTimeMillis()
    val first = eventually(60_000) { b.entries().size >= n }
    check(first, "bench: the first sync of $n logins reached the guest in ${System.currentTimeMillis() - t} ms" +
        " (host ${a.entries().size}, guest ${b.entries().size}, linked ${a.link?.linked}/${b.link?.linked})")
    Thread.sleep(2_000)
    for (k in listOf(n, n * 2)) {
        val real = (0 until k).map { login("site${it % (k * 4 / 5)}.com", "user$it@example.com", "Pw-" + hex(randomBytes(7)) + "-$it") }
        t = System.currentTimeMillis()
        Health().report(real)
        println("      health report of $k logins in ${System.currentTimeMillis() - t} ms")
    }
    a.lock(); b.lock()
    for (round in 1..2) {
        t = System.currentTimeMillis()
        val (oh, og) = hostAndJoin(a, b, "bench")
        // Before either session is given to its link: the list each device shows at once.
        val at = System.currentTimeMillis()
        val early = listOf(oh, og).map { o -> (o as? Outcome.Unlocked)?.vault?.let { v -> v.preview(); v.contents.entries.size to v.ready } }
        check(early.all { it == (n to false) }, "bench: unlock $round, each device lists its $n logins at once, " +
            "before the first reconcile (${System.currentTimeMillis() - at} ms; $early)")
        val ok = a.adopt(oh) && b.adopt(og)
        val opened = System.currentTimeMillis() - t
        val shown = eventually(60_000) { a.entries().size >= n && b.entries().size >= n }
        val ms = System.currentTimeMillis() - t
        check(ok && shown && ms < 3_000, "bench: unlock $round linked in $opened ms, both lists shown in $ms ms" +
            " (host ${a.entries().size}, guest ${b.entries().size}, linked ${a.link?.linked}/${b.link?.linked})")
        a.lock(); b.lock()
    }
}
