// The network lab: an in-memory stand-in for tailcat and iroh between the
// harness's simulated devices (TailcatLab in Tailcat.kt), offline, with what
// real networks do to Vulti: a slow relay, a phone on mobile data, a link that
// goes silent (a phone asleep, a relay that lost the other side), a connection
// cut part way, a device with no network at all. Plus a local "host" that
// accepts and never answers: Wi-Fi that keeps devices from talking to each
// other. The mirror of the Apple harness's NetLab.swift / NetLabTest.swift.
//
// Each part is a bug that shipped because the harness only ever used a
// perfect loopback (flows/bugs-found.md, layer multi-device-network):
//
//   - a phone on mobile data, nothing local: setup, unlock and sync still go
//     through, in time (b3-26, b6-13, b6-16);
//   - Wi-Fi that keeps devices apart: a local host that takes the hello and
//     never answers must not hold up the internet way (b5-33, b6-14);
//   - a big vault (1,500 logins) over a mobile link reaches the phone, and a
//     later edit sends the change, not the vault (b3-06, b5-22, b7-10);
//   - 30 changes on a good link arrive in seconds, not minutes (b8-02);
//   - a connection cut part way through the big sync: the next one finishes
//     it, and both devices end the same (b3-13, b7-20, b7-22);
//   - a device that goes quiet (asleep, out of signal): the other side sees
//     the link lost, and when it is back both sides' changes meet, once each;
//   - a device with no network does not hold up the others (b6-14).
//
// Run alone: `android/engine-test/run.sh netlab`. Every part runs even after
// one fails, so one run shows each network bug; the run fails at the end.
// Times are printed; the limits are generous on purpose.
import uniffi.vulti_ffi.packSummary
import com.vulti.engine.*
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class NetLab : TailcatLab {
    /** How bytes go between two devices, each way. */
    data class Path(
        /** One way. */
        val latencyMs: Long = 20,
        val bytesPerSecond: Double = 8_000_000.0,
        /** Dials get no answer (and wait out their timeout, as a real one does). */
        val down: Boolean = false,
        /** Dials connect, and then nothing arrives either way: a relay that lost the other side. */
        val silent: Boolean = false,
        /** Each connection fails once this many bytes have gone over it, either way. */
        val cutAfter: Int? = null,
    ) {
        companion object {
            val wifi = Path()
            /** A phone on mobile data through a far relay. */
            val mobile = Path(latencyMs = 90, bytesPerSecond = 1_000_000.0)
            /** A poor hotel or plane network. */
            val poor = Path(latencyMs = 300, bytesPerSecond = 150_000.0)
        }
    }

    data class Dialed(val from: String, val to: String, val port: Int, val ok: Boolean)

    private val lock = Any()
    private val names = java.util.IdentityHashMap<TailcatNode, String>()
    private val addresses = HashMap<String, Pair<TailcatNode, String>>()
    private val paths = HashMap<String, Path>()
    private val offline = HashSet<String>()
    private val live = ArrayList<Pair<Pair<String, String>, LabPipe>>()
    private val sent = HashMap<String, Long>()
    val dials = CopyOnWriteArrayList<Dialed>()
    @Volatile var standard = Path()
    /** Every delivery, in order of arrival time. */
    val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "lab-deliver").apply { isDaemon = true } }

    /** Device [name] (whose files are [files]) is on this lab's network. */
    fun node(name: String, files: DeviceStore): TailcatNode =
        TailcatNode.forLab(files, this).also { synchronized(lock) { names[it] = name } }

    /** How bytes go between [a] and [b] (both ways). */
    fun set(a: String, b: String, p: Path) = synchronized(lock) { paths["$a>$b"] = p; paths["$b>$a"] = p }
    fun path(a: String, b: String): Path = synchronized(lock) { paths["$a>$b"] ?: standard }

    /** [name] has no network: no address, no dial gets to it, and its live connections go silent. */
    fun goOffline(name: String) {
        val pipes = synchronized(lock) {
            offline.add(name)
            live.filter { it.first.first == name || it.first.second == name }.map { it.second }
        }
        pipes.forEach { it.stall() }
    }
    fun goOnline(name: String) { synchronized(lock) { offline.remove(name) } }

    /** [name]'s app is closed without a word: its connections go silent, and the other ends are never told, whatever [name] closes later. */
    fun vanish(name: String) {
        val pipes = synchronized(lock) { live.filter { it.first.first == name || it.first.second == name }.map { it.second } }
        pipes.forEach { it.stall(untold = true) }
    }

    /** Fails every live connection of [name] at once (both ends see it closed). */
    fun cut(name: String) {
        val pipes = synchronized(lock) { live.filter { it.first.first == name || it.first.second == name }.map { it.second } }
        pipes.forEach { it.close() }
    }

    /** Bytes [a] has sent to [b] so far, over every connection. */
    fun bytes(a: String, b: String): Long = synchronized(lock) { sent["$a>$b"] ?: 0L }
    fun resetCounts() { synchronized(lock) { sent.clear() }; dials.clear() }
    fun count(a: String, b: String, n: Int) = synchronized(lock) { sent["$a>$b"] = (sent["$a>$b"] ?: 0L) + n }

    // ---- TailcatLab

    override fun join(node: TailcatNode): String? = synchronized(lock) {
        val name = names[node] ?: return null
        if (name in offline) return null
        val a = "tclab-" + name.replace(" ", "-").lowercase()
        addresses[a] = node to name
        a
    }

    override fun leave(node: TailcatNode) { synchronized(lock) { addresses.values.removeIf { it.first === node } } }

    override fun dial(node: TailcatNode, address: String, port: Int, timeoutMs: Long, cancelled: () -> Boolean): FrameConnection? {
        val me: String; val target: TailcatNode?; val targetName: String?; val isOffline: Boolean
        synchronized(lock) {
            me = names[node] ?: "?"
            val t = addresses[address]
            target = t?.first; targetName = t?.second
            isOffline = me in offline || t == null || t.second in offline
        }
        val p = if (targetName != null) path(me, targetName) else standard
        if (target == null || targetName == null || isOffline || p.down) {
            // No answer: a real dial waits until its timeout.
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end && !cancelled()) Thread.sleep(50)
            dials.add(Dialed(me, targetName ?: address, port, false))
            return null
        }
        // The handshake: a round trip.
        Thread.sleep(2 * p.latencyMs)
        if (cancelled()) return null
        val pipe = LabPipe(this, me, targetName, p)
        synchronized(lock) {
            live.removeIf { it.second.isClosed }
            live.add((me to targetName) to pipe)
        }
        dials.add(Dialed(me, targetName, port, true))
        if (!p.silent) target.labAccepted(FrameConnection(pipe.end(1)), port)
        return FrameConnection(pipe.end(0))
    }
}

/** One connection: two ends, each way a queue that delivers after the path's latency at its bandwidth. */
class LabPipe(private val lab: NetLab, a: String, b: String, private val path: NetLab.Path) {
    val names = arrayOf(a, b)
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val lock = Object()
    /** What has arrived at each side and is not read yet. */
    private val inbox = arrayOf(ArrayDeque<ByteArray>(), ArrayDeque<ByteArray>())
    private val headOff = intArrayOf(0, 0)
    /** On its way from each side, in order. */
    private val outbox = arrayOf(ArrayDeque<Pair<ByteArray, Boolean>>(), ArrayDeque<Pair<ByteArray, Boolean>>())
    /** The side that will get nothing more: its peer shut its output. */
    private val ended = booleanArrayOf(false, false)
    private val busyUntil = longArrayOf(0L, 0L)
    private var passed = 0L
    private var stalled = path.silent
    @Volatile var isClosed = false
        private set

    fun end(side: Int): Transport = LabEnd(this, side)

    /** Nothing more arrives either way, and nothing says so: the other side just went quiet. */
    fun stall(untold: Boolean = false) = synchronized(lock) { stalled = true; if (untold) this.untold = true }

    /** [stall]ed for good: a side that closes ends only its own end. */
    private var untold = false
    private val shut = booleanArrayOf(false, false)

    fun close() = synchronized(lock) { isClosed = true; lock.notifyAll() }
    fun close(side: Int) = synchronized(lock) { if (untold) { shut[side] = true; lock.notifyAll() } else close() }

    /** [side] sends [data]: it reaches the other side after the path's time. */
    fun send(side: Int, data: ByteArray, final: Boolean) {
        val delay: Long
        synchronized(lock) {
            if (isClosed) throw SocketException("lab: closed")
            if (stalled) return
            val now = System.nanoTime()
            val start = maxOf(now, busyUntil[side])
            busyUntil[side] = start + (data.size * 1e9 / path.bytesPerSecond).toLong()
            delay = busyUntil[side] + path.latencyMs * 1_000_000 - now
            outbox[side].addLast(data to final)
        }
        // Each delivery takes the oldest on its way: the order is kept whatever the scheduler does with ties.
        lab.scheduler.schedule({ deliver(side) }, maxOf(0L, delay), TimeUnit.NANOSECONDS)
    }

    private fun deliver(from: Int) {
        val to = 1 - from
        var cut = false
        val n: Int
        synchronized(lock) {
            val (d0, final) = outbox[from].removeFirstOrNull() ?: return
            if (stalled || isClosed) return
            var data = d0
            val limit = path.cutAfter
            if (limit != null && passed + data.size >= limit) {
                data = data.copyOf(maxOf(0, (limit - passed).toInt()))
                cut = true
            }
            passed += data.size
            n = data.size
            if (data.isNotEmpty()) inbox[to].addLast(data)
            if (final) ended[to] = true
            lock.notifyAll()
        }
        if (n > 0) lab.count(names[from], names[to], n)
        if (cut) close()
    }

    fun read(side: Int, b: ByteArray, off: Int, len: Int, timeoutMs: Int): Int {
        if (len == 0) return 0
        synchronized(lock) {
            val deadline = if (timeoutMs > 0) System.currentTimeMillis() + timeoutMs else 0L
            while (true) {
                val q = inbox[side]
                if (q.isNotEmpty()) {
                    var got = 0
                    while (got < len && q.isNotEmpty()) {
                        val head = q.first()
                        val take = minOf(len - got, head.size - headOff[side])
                        System.arraycopy(head, headOff[side], b, off + got, take)
                        got += take
                        headOff[side] += take
                        if (headOff[side] == head.size) { q.removeFirst(); headOff[side] = 0 }
                    }
                    return got
                }
                if (isClosed || shut[side]) throw SocketException("lab: closed")
                if (ended[side]) return -1
                if (deadline > 0) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) throw SocketTimeoutException("lab: read timed out")
                    lock.wait(left)
                } else lock.wait()
            }
        }
    }
}

/** One end of a [LabPipe], as a tailcat connection through a relay. */
class LabEnd(private val pipe: LabPipe, private val side: Int) : Transport {
    @Volatile private var timeoutMs = 0
    override val viaTailcat: Boolean get() = true
    override val direct: Boolean? get() = false
    override val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int = pipe.read(side, b, off, len, timeoutMs)
        override fun close() = pipe.close(side)
    }
    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = pipe.send(side, b.copyOfRange(off, off + len), false)
        override fun close() = pipe.close(side)
    }
    override fun setReadTimeout(ms: Int) { timeoutMs = ms }
    override fun shutdownOutput() = pipe.send(side, ByteArray(0), true)
    override fun close() = pipe.close(side)
}

/** A host on the local network that takes the connection and never says a word: Wi-Fi with client isolation, a captive portal, a firewall. */
class BlackHole {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val held = CopyOnWriteArrayList<Socket>()
    val address = InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)
    init {
        thread(name = "lab-blackhole", isDaemon = true) {
            while (true) { held.add(try { server.accept() } catch (_: Exception) { break }) }
        }
    }
    fun stop() { try { server.close() } catch (_: Exception) {}; held.forEach { try { it.close() } catch (_: Exception) {} } }
}

// ------------------------------------------------------------------ the parts

private const val LAB_VAULT = "lab vault"
private val labFailed = mutableListOf<String>()

/** Every check is printed; a failed one is kept for the summary and the run goes on. */
private fun labCheck(ok: Boolean, what: String) {
    check(ok, what)
    if (!ok) labFailed.add(what)
}

/** A known gap: measured and printed every run, not failed, until fixed (then a check again). */
private val labGaps = mutableListOf<String>()
private fun labGap(ok: Boolean, what: String) {
    println((if (ok) "ok    " else "GAP   ") + what)
    if (!ok) labGaps.add(what)
}

/** One part: an exception in it is a failed check, and the next part still runs. */
private fun part(name: String, body: () -> Unit) {
    println("-- net lab: $name")
    SyncTrace.say { "== $name" }
    try { body() } catch (t: Throwable) {
        labCheck(false, "$name: stopped by ${t::class.java.simpleName}: ${t.message}")
    }
}

private fun secs(ms: Long) = String.format("%.1f s", ms / 1000.0)
private fun since(t: Long) = System.currentTimeMillis() - t
private fun hosts(d: Device) = d.entries().map { it.host }.toHashSet()
private fun noTwice(d: Device) = d.entries().map { it.id }.let { it.size == it.toSet().size }
private fun stopAuto(vararg ds: Device) {
    ds.forEach { it.auto.stop() }
    eventually(10_000) { ds.all { it.liveAutoLinks().isEmpty() } }
}
private fun autoLinked(a: Device, aId: Int, b: Device, bId: Int) =
    a.liveAutoLinks().any { it.peerId == bId } && b.liveAutoLinks().any { it.peerId == aId }

fun netLabTest() {
    Tailnet.testAddresses = emptyList()
    val lab = NetLab()
    // The test harness's short link timers (the Swift lab's Link.Timing(ping: 1, lost: 4)), so a lost link shows in seconds.
    val cfg = EngineConfig(helloTimeoutMs = 15_000, pingMs = 1_000, deadMs = 4_000, bindAddress = InetAddress.getLoopbackAddress(),
        autoYieldMs = 300, autoRetryMs = 500, tailcat = true, autoDialMs = 2_000)
    // Each device on a local network of its own: only what a part puts there is found locally.
    val mNet = LocalNet(); val pNet = LocalNet(); val aNet = LocalNet()
    val m = Device("Lab Mac", mNet, config = cfg)
    val p = Device("Lab Phone", pNet, config = cfg)
    val a = Device("Lab Android", aNet, config = cfg)
    for (d in listOf(m, p, a)) lab.node(d.name, d.store)
    // NETLAB_TRACE=1: what the links and automatic sync do, with the time (ms since the start).
    if (System.getenv("NETLAB_TRACE") != null) {
        val t0 = System.currentTimeMillis()
        SyncTrace.sink = { println("      [${System.currentTimeMillis() - t0}] $it") }
        for (d in listOf(m, p, a)) d.auto.log = { println("      [${System.currentTimeMillis() - t0}] [${d.name}] $it") }
    }
    var ready = false

    part("setup of three devices, the Android on mobile data with nothing local") {
        lab.set(m.name, a.name, NetLab.Path.mobile)
        lab.set(p.name, a.name, NetLab.Path.mobile)
        val t = System.currentTimeMillis()
        m.setupQrs.clear()
        val outM = m.async { m.biometrics(); it.hostSetup(m.vaults.locate(LAB_VAULT), 3) }
        val (_, qr1) = m.setupQrs.next()
        // The phone is on the Mac's Wi-Fi: it finds the setup host there too.
        pNet.fixed += mNet.advertised.map { (n, addr) -> HubCandidate(n, addr) }
        val outP = p.scan(qr1)
        val (_, qr2) = m.setupQrs.next()
        val outA = a.scan(qr2)
        val oM = outM.next(); val oP = outP.next(); val oA = outA.next()
        val took = since(t)
        pNet.fixed.clear()
        val hosted = oM as? Outcome.SetupHosted
        hosted?.vault?.lock(); (oP as? Outcome.SetupDone)?.vault?.lock(); (oA as? Outcome.SetupDone)?.vault?.lock()
        println("      took ${secs(took)}")
        ready = hosted != null && oP is Outcome.SetupDone && oA is Outcome.SetupDone
        labCheck(ready, "three devices set up with one only reachable over the internet ($oM / $oP / $oA)")
        labCheck(ready && took < 20_000, "in ${secs(took)} (limit 20 s)")
        if (ready) labCheck(m.stored(LAB_VAULT)?.tcs?.size == 2 && a.vaults.mainRoster()?.tcs?.size == 2,
            "every device keeps the others' internet addresses (Mac ${m.stored(LAB_VAULT)?.tcs?.keys}, Android ${a.vaults.mainRoster()?.tcs?.keys})")
    }
    if (!ready) { summary(); return }

    part("unlock on mobile data, nothing local") {
        val t = System.currentTimeMillis()
        val ok = unlockBoth(m, a, LAB_VAULT)
        val took = since(t)
        println("      took ${secs(took)}")
        labCheck(ok && m.link?.linked == true && a.link?.linked == true, "the Android unlocks with the Mac over the internet alone")
        labCheck(ok && took < 10_000, "in ${secs(took)} (limit 10 s)")
        m.lock(); a.lock()
    }

    part("Wi-Fi that keeps devices apart (a local host that never answers)") {
        val hole = BlackHole()
        pNet.fixed += HubCandidate(m.name, hole.address)
        val t = System.currentTimeMillis()
        val ok = unlockBoth(m, p, LAB_VAULT)
        val took = since(t)
        println("      took ${secs(took)}")
        labCheck(ok, "the phone still unlocks, over the internet")
        labCheck(ok && took < 8_000, "without waiting out the silent local host: ${secs(took)} (limit 8 s)")
        pNet.fixed.clear()
        hole.stop()
        m.lock(); p.lock()
    }

    part("a bot's ask made while the vault is locked shows soon after it is unlocked") {
        // As in the app: a round of dials a minute, but every askDialMs while an ask waits; a session quiet for 50 s is lost.
        val bot = Device("Lab Bot", LocalNet(), config = EngineConfig(helloTimeoutMs = 15_000, pingMs = 1_000, deadMs = 50_000,
            bindAddress = InetAddress.getLoopbackAddress(), autoYieldMs = 300, autoRetryMs = 500, tailcat = true, autoDialMs = 60_000, askDialMs = 2_000), windowMs = 14_000)
        lab.node(bot.name, bot.store)
        if (!unlockBoth(m, p, LAB_VAULT)) { labCheck(false, "(Mac and phone unlocked)"); return@part }
        val bank = m.vault!!.add("bank.example", "bot", "b4nk", "")
        m.vault!!.setShared(m.entry(bank.id)!!, true)
        m.qrs.clear(); m.asked.clear()
        val h = m.hostShare()
        val qr = m.qrs.next()
        val g = bot.async { val s = readScan(qr); it.joinShare(s.qr, s.tailcat, agent = true) }
        m.asked.poll(10, TimeUnit.SECONDS)
        m.engine.answerShare(true)
        val (hb, gb) = h.next() to g.next()
        // (The lab drops what is on its way when a side closes, so the Mac may miss the last `share_done`.)
        labCheck(gb is Outcome.SharedBy, "the bot joins over the internet ($hb / $gb)")
        m.lock(); p.lock()
        m.auto.start(); bot.auto.start()
        Thread.sleep(4_000)
        val ask = bot.auto.askLogins(listOf(bank.id), "use", "Pay the bill", "Lab Bot")!!
        Thread.sleep(3_000)
        labCheck(m.auto.loginAsks().isEmpty() && !bot.auto.ownerUnlockedNow(), "locked, the Mac takes no ask")
        labCheck(unlockBoth(m, p, LAB_VAULT), "(unlocked)")
        val t = System.currentTimeMillis()
        val shown = eventually(20_000) { m.auto.loginAsks().any { it.id == ask } }
        labCheck(shown && since(t) < 10_000, "the ask shows ${secs(since(t))} after the unlock (limit 10 s; the next round of dials is a minute away)")
        labCheck(eventually { bot.auto.ownerUnlockedNow() }, "and the bot knows an unlocked device has it")

        // The app is closed without a word and opened again: the bot's session with it looks open, with nothing behind it.
        // (The Mac's own end, at its short timers, is over by the time it is back.)
        m.auto.declineLoginAsk(ask)
        labCheck(eventually { bot.auto.pendingLoginAsk() == null }, "(answered)")
        lab.vanish(m.name)
        Thread.sleep(5_000)
        val asked = System.currentTimeMillis()
        val second = bot.auto.askLogins(listOf(bank.id), "use", "Pay the next bill", "Lab Bot")!!
        val seen = eventually(40_000) { m.auto.loginAsks().any { it.id == second } }
        labCheck(seen && since(asked) < 15_000, "an ask made just after the app was closed and reopened shows in ${secs(since(asked))} (limit 15 s; the lost session would be noticed after 50 s)")
        bot.auto.stop()
        stopAuto(m, p)
        m.lock(); p.lock()
    }

    var unlocked = false
    var bigBytes = 0L
    val logins = (0 until 1500).map { i ->
        login("site$i.example", "user$i@example.com", "pw-$i-" + hex(randomBytes(4))).let { if (i % 3 == 0) it.copy(notes = "note $i") else it }
    }
    part("a big vault over mobile data") {
        lab.set(m.name, p.name, NetLab.Path.mobile)
        unlocked = unlockBoth(m, p, LAB_VAULT)
        labCheck(unlocked, "(Mac and phone unlocked)")
        if (!unlocked) return@part
        m.link?.bye()
        eventually { m.link?.linked != true && p.link?.linked != true }
        m.vault!!.addAll(logins)
        val want = logins.map { it.host }
        lab.resetCounts()
        val t = System.currentTimeMillis()
        m.auto.start(); p.auto.start()
        val arrived = eventually(90_000) { hosts(p).containsAll(want) }
        val took = since(t)
        bigBytes = lab.bytes(m.name, p.name)
        println("      1,500 logins in ${secs(took)}, ${bigBytes / 1024} KB Mac to phone, ${lab.bytes(p.name, m.name) / 1024} KB back")
        labCheck(arrived, "an import of 1,500 logins on the Mac reaches the phone over mobile data (${hosts(p).count { it.startsWith("site") }} of 1,500)")
        labCheck(arrived && took < 45_000, "in ${secs(took)} (limit 45 s at 1 MB/s)")
        labCheck(eventually(15_000) { same(m.entries(), p.entries()) }, "both end with the same vault")

        Thread.sleep(1_500)
        lab.resetCounts()
        val one = m.entries().first { it.host == "site7.example" }
        m.vault!!.edit(one, one.host, one.username, "changed-once", one.notes, one.quick)
        labCheck(eventually(15_000) { p.entry(one.id)?.password == "changed-once" }, "one edit reaches the phone")
        Thread.sleep(500)
        val editBytes = lab.bytes(m.name, p.name)
        println("      one edit sent $editBytes bytes")
        labCheck(editBytes < maxOf(64 * 1024L, bigBytes / 20),
            "an edit sends the change, not the vault: ${editBytes / 1024} KB of ${bigBytes / 1024} KB")
    }

    part("30 changes on a good link") {
        if (!unlocked) { labCheck(false, "(needs the unlocked pair above)"); return@part }
        lab.set(m.name, p.name, NetLab.Path.wifi)
        stopAuto(m, p)
        m.auto.start(); p.auto.start()
        val t = System.currentTimeMillis()
        val thirty = (0 until 30).map { i -> p.vault!!.add("thirty$i.example", "t$i", "pw$i", "").host }
        println("      saving took ${secs(since(t))}")
        val arrived = eventually(60_000) { hosts(m).containsAll(thirty) }
        val took = since(t)
        println("      took ${secs(took)}")
        labCheck(arrived, "30 changes saved one by one on the phone all reach the Mac")
        labCheck(took < 8_000, "and in ${secs(took)} (limit 8 s; with the release core, as the apps have it)")
        stopAuto(m, p)
    }

    val cutting = NetLab.Path.mobile.copy(cutAfter = 150_000)
    part("the connection cut part way through a big sync") {
        if (!unlocked) { labCheck(false, "(needs the unlocked pair above)"); return@part }
        val more = (0 until 1500).map { i -> login("more$i.example", "m$i", "pw-m-$i") }
        m.vault!!.addAll(more)
        lab.set(m.name, p.name, cutting)
        lab.resetCounts()
        m.auto.start(); p.auto.start()
        eventually(10_000) { lab.dials.any { it.ok && setOf(it.from, it.to) == setOf(m.name, p.name) } }
        Thread.sleep(3_000)
        val cuts = lab.dials.count { it.ok }
        lab.set(m.name, p.name, NetLab.Path.mobile)
        val t = System.currentTimeMillis()
        val want = more.map { it.host }
        val healed = eventually(90_000) { hosts(p).containsAll(want) }
        println("      healed ${secs(since(t))} after the cuts stopped ($cuts connections while cutting)")
        labCheck(healed, "after the cut, the next connection brings the rest (${hosts(p).count { it.startsWith("more") }} of 1,500)")
        labCheck(eventually(15_000) { same(m.entries(), p.entries()) }, "both end with the same vault (Mac ${m.entries().size}, phone ${p.entries().size})")
        labCheck(noTwice(p), "no login twice")
    }

    part("repeated cuts still make progress") {
        if (!unlocked) { labCheck(false, "(needs the unlocked pair above)"); return@part }
        stopAuto(m, p)
        val third = (0 until 1500).map { i -> login("third$i.example", "c$i", "pw-c-$i") }
        m.vault!!.addAll(third)
        // Every connection opens with what each side holds: a sketch (about 14 bits a record), or
        // to a device from before, a summary (32 bytes a record, 236 KB here). Then each lands
        // what parts it can before the cut, and the next goes on from there.
        lab.set(m.name, p.name, cutting)
        lab.resetCounts()
        m.auto.start(); p.auto.start()
        val want = third.map { it.host }
        val t = System.currentTimeMillis()
        val through = eventually(90_000) { hosts(p).containsAll(want) }
        val got = hosts(p).count { it.startsWith("third") }
        println("      $got of 1,500 arrived in ${secs(since(t))} with every connection cut at 150 KB (${lab.dials.count { it.ok }} connections)")
        labCheck(through, "a link that drops every 150 KB still gets a big change across ($got of 1,500)")
        labCheck(eventually(15_000) { same(m.entries(), p.entries()) }, "and both end with the same vault")
        labCheck(noTwice(p), "no login twice")
        stopAuto(m, p)
        lab.set(m.name, p.name, NetLab.Path.mobile)
    }

    part("a connection with nothing to sync costs little") {
        if (!unlocked) { labCheck(false, "(needs the unlocked pair above)"); return@part }
        stopAuto(m, p)
        Thread.sleep(500)
        val summaries = packSummary(m.vault!!.summary()).size + packSummary(p.vault!!.summary()).size
        lab.resetCounts()
        m.auto.start(); p.auto.start()
        labCheck(eventually(20_000) { autoLinked(m, 1, p, 2) }, "(linked)")
        Thread.sleep(3_000)
        val bytes = lab.bytes(m.name, p.name) + lab.bytes(p.name, m.name)
        println("      ${bytes / 1024} KB both ways for ${m.entries().size} logins (the summaries alone: ${summaries / 1024} KB)")
        labCheck(bytes < 64 * 1024, "a connection between two devices with the same ${m.entries().size} logins sends ${bytes / 1024} KB (limit 64 KB)")
        labCheck(same(m.entries(), p.entries()), "and they stay the same")
        stopAuto(m, p)
    }

    part("devices from before sketches still sync") {
        if (!unlocked) { labCheck(false, "(needs the unlocked pair above)"); return@part }
        stopAuto(m, p)
        RawFrames.sketches = false
        try {
            val e = m.vault!!.add("before-sketches.example", "old", "pw", "")
            lab.resetCounts()
            m.auto.start(); p.auto.start()
            labCheck(eventually(30_000) { p.entry(e.id) != null }, "a change reaches the phone with summaries, as before")
            labCheck(eventually(15_000) { same(m.entries(), p.entries()) }, "and both end the same")
            stopAuto(m, p)
        } finally {
            RawFrames.sketches = true
        }
    }

    part("a device goes quiet, and comes back") {
        if (!unlocked) { labCheck(false, "(needs the unlocked pair above)"); return@part }
        m.auto.start(); p.auto.start()
        labCheck(eventually(20_000) { autoLinked(m, 1, p, 2) }, "(linked)")
        lab.goOffline(p.name)
        val t = System.currentTimeMillis()
        val noticed = eventually(15_000) { m.liveAutoLinks().none { it.peerId == 2 } }
        labCheck(noticed, "the Mac sees the phone's link lost after it went quiet, in ${secs(since(t))} (limit 15 s)")
        val onMac = m.vault!!.add("while-away-mac.example", "a", "1", "")
        val onPhone = p.vault!!.add("while-away-phone.example", "b", "2", "")
        lab.goOnline(p.name)
        val t2 = System.currentTimeMillis()
        val met = eventually(30_000) { onPhone.host in hosts(m) && onMac.host in hosts(p) }
        println("      met ${secs(since(t2))} after it came back")
        labCheck(met, "back online, each side gets the other's change")
        val t3 = System.currentTimeMillis()
        val same = eventually(90_000) { same(m.entries(), p.entries()) }
        labCheck(same, "and they end the same (Mac ${m.entries().size}, phone ${p.entries().size})")
        labGap(since(t3) < 15_000, "the same within 15 s of meeting: ${secs(since(t3))} (the cut batch still coming)")
        labCheck(noTwice(m), "no login twice")
        stopAuto(m, p)
    }

    part("a device with no network does not hold up the others") {
        m.lock(); p.lock()
        lab.goOffline(a.name)
        val ok = unlockBoth(m, p, LAB_VAULT)
        labCheck(ok, "(Mac and phone unlocked)")
        if (!ok) return@part
        m.link?.bye()
        eventually { m.link?.linked != true && p.link?.linked != true }
        val t = System.currentTimeMillis()
        SyncTrace.say { "(automatic sync starts)" }
        m.auto.start(); p.auto.start()
        SyncTrace.say { "(automatic sync started, ${since(t)} ms)" }
        val linked = eventually(15_000) { p.liveAutoLinks().any { it.peerId == 1 } }
        val took = since(t)
        labCheck(linked && took < 15_000, "the phone links to the Mac in ${secs(took)} while its dial to the away Android waits (limit 15 s)")
        labGap(took < 6_000, "the phone links to the Mac in ${secs(took)} while its dial to the away Android waits (limit 6 s)")
        labCheck(eventually(20_000) { Connections.waiting().firstOrNull { it.key == 3 }?.attempt == Connections.Attempt.NO_ANSWER },
            "and the Inbox says the Android does not answer (${Connections.waiting().firstOrNull { it.key == 3 }?.attempt})")
        stopAuto(m, p)
        m.lock(); p.lock()
        lab.goOnline(a.name)
    }
    summary()
    Tailnet.testAddresses = null
}

private fun summary() {
    if (labGaps.isNotEmpty()) { println("net lab: ${labGaps.size} known gap(s)"); labGaps.forEach { println("  - $it") } }
    if (labFailed.isEmpty()) println("net lab: every part passed")
    else { println("net lab: ${labFailed.size} failed"); labFailed.forEach { println("  - $it") } }
}
