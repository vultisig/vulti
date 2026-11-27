// Desktop JVM test of the phone protocol engine (com.vulti.engine) over real
// loopback TCP, against docs/APP-PROTOCOL.md v2:
//  - setup: two engines pair with a test Mac written from the document;
//  - unlock as guest of the test Mac (a v2 host, also written from the doc);
//  - unlock with one engine hosting and the other as guest;
//  - live sync over the link in both directions, ping, bye, dropped and
//    silent connections, denied, unknown devices;
//  - quick tier (Get, locked Add, rebuild), pending saves, list sort/search.
// Software P-256 keys stand in for AndroidKeyStore.
//
// Run with android/engine-test/run.sh [rounds].
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.KeyAgreement
import kotlin.concurrent.thread
import kotlin.system.exitProcess

// ------------------------------------------------------------------ helpers

fun fixed32(n: BigInteger): ByteArray {
    val raw = n.toByteArray()
    return ByteArray(32).also { out ->
        val take = minOf(raw.size, 32)
        raw.copyInto(out, 32 - take, raw.size - take, raw.size)
    }
}

val p256: ECParameterSpec = AlgorithmParameters.getInstance("EC")
    .apply { init(ECGenParameterSpec("secp256r1")) }
    .getParameterSpec(ECParameterSpec::class.java)

fun fromX963(bytes: ByteArray): java.security.PublicKey {
    val point = ECPoint(BigInteger(1, bytes.copyOfRange(1, 33)), BigInteger(1, bytes.copyOfRange(33, 65)))
    return KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, p256))
}

class SoftwareIdentity : IdentityKeyProvider {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val pub = (pair.public as ECPublicKey).let { byteArrayOf(4) + fixed32(it.w.affineX) + fixed32(it.w.affineY) }
    override fun publicKey() = pub.copyOf()
    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(message); sign() }
}

/** Software stand-in for the keystore quick key: usable only until [authorizedUntil] (ms). */
class WindowKey(private val windowMs: Long) : DeviceKeyProvider {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    @Volatile var authorizedUntil = 0L
    @Volatile var uses = 0
    fun authenticate() { authorizedUntil = System.currentTimeMillis() + windowMs }
    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        if (System.currentTimeMillis() > authorizedUntil) throw VultiException.DeviceKey("user not authenticated")
        uses++
        return KeyAgreement.getInstance("ECDH").run {
            init(pair.private); doPhase(fromX963(peerPublicKey), true); generateSecret()
        }
    }
}

class MemoryStore : VaultStore {
    @Volatile var state: VaultState? = null
    @Volatile var share: ByteArray? = null
    @Volatile var quick: ByteArray? = null
    override fun load() = state
    override fun loadKeyShare() = share!!
    override fun saveSetup(state: VaultState, keyShare: ByteArray) { this.state = state; share = keyShare }
    @Synchronized override fun saveLog(log: ByteArray) { state = state!!.let { VaultState(it.deviceId, it.roster, it.vault, log) } }
    override fun loadQuick() = quick
    override fun saveQuick(bytes: ByteArray) { quick = bytes }
}

var failures = 0
var checks = 0
fun check(ok: Boolean, what: String) {
    checks++
    println((if (ok) "ok    " else "FAIL  ") + what)
    if (!ok) failures++
}

fun <T> LinkedBlockingQueue<T>.next(): T = poll(30, TimeUnit.SECONDS) ?: error("timed out waiting")

fun eventually(timeoutMs: Long = 10_000, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (cond()) return true
        Thread.sleep(20)
    }
    return cond()
}

inline fun <reified T : Throwable> throws(block: () -> Unit): Boolean =
    try { block(); false } catch (e: Throwable) { e is T }

/** The local network: hosts advertised by engines (Advertiser) plus fixed ones. */
class LocalNet {
    val advertised = ConcurrentHashMap<String, InetSocketAddress>()
    /** name -> address to hand out instead (a proxy in front of the host). */
    val rewrite = ConcurrentHashMap<String, InetSocketAddress>()
    val fixed = mutableListOf<HubCandidate>()
    val finder = HubFinder {
        fixed + advertised.map { (n, a) -> HubCandidate(n, rewrite[n] ?: a) }
    }
    fun advertiser() = object : Advertiser {
        var mine: String? = null
        override fun start(name: String, port: Int) {
            mine = name; advertised[name] = InetSocketAddress(InetAddress.getLoopbackAddress(), port)
        }
        override fun stop() { mine?.let { advertised.remove(it) } }
    }
}

val fast = EngineConfig(helloTimeoutMs = 5_000, pingMs = 300, deadMs = 1_200, bindAddress = InetAddress.getLoopbackAddress())

/** One phone: identity, store, engine, a scripted user, quick tier. */
class Device(val name: String, net: LocalNet) {
    val identity = SoftwareIdentity()
    val store = MemoryStore()
    @Volatile var asked: String? = null
    @Volatile var approve = true
    @Volatile var qr: String? = null
    val qrs = LinkedBlockingQueue<String>()
    val stages = mutableListOf<Stage>()
    var engine: Engine
    val key = WindowKey(windowMs = 2_000)
    val quick = QuickTier(store, key, authWindowMs = 2_000)
    var vault: VaultSession? = null
    var link: Link? = null

    init {
        engine = Engine(identity, store, net.finder, net.advertiser(), name, object : EngineListener {
            override fun onStage(stage: Stage) { synchronized(stages) { stages.add(stage) } }
            override fun onAsk(peerName: String) {
                asked = peerName
                if (approve) biometrics() // the app approves only after BiometricPrompt succeeds
                engine.decide(approve)
            }
            override fun onQr(qr: String) { this@Device.qr = qr; qrs.put(qr) }
        }, fast)
    }

    fun async(body: (Engine) -> Outcome): LinkedBlockingQueue<Outcome> {
        val q = LinkedBlockingQueue<Outcome>()
        thread(name = "phone-$name", isDaemon = true) { q.put(try { body(engine) } catch (e: Throwable) { Outcome.Failed("threw $e") }) }
        return q
    }

    /** What the app does with an Unlocked outcome. */
    fun adopt(o: Outcome): Boolean {
        val u = o as? Outcome.Unlocked ?: return false
        vault = u.vault
        link = u.link
        u.vault.listeners.add(object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) { quick.noteEntries(contents.entries); quick.rebuildIfApproved() }
        })
        u.link.start()
        return true
    }

    fun lock() {
        link?.bye()
        vault?.lock()
        quick.locked()
        link = null; vault = null
    }

    fun entries() = vault?.contents?.entries ?: emptyList()
    fun entry(id: String) = vault?.entry(id)

    /** The user passes biometrics. */
    fun biometrics() { key.authenticate(); quick.approved() }
}

// --------------------------------------------------------------- test Mac

class HubPeer(val conn: FrameConnection, val session: SecureSession) {
    var id = 0
    fun send(m: JsonObject) = synchronized(this) {
        conn.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(m).toByteArray()))))
    }
}

/** Device 1, written from the protocol document (v2). */
class TestHub(val name: String = "Test Mac") {
    val identity = SoftwareIdentity()
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val address = InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)
    @Volatile private var initiator: SessionInitiator? = null
    @Volatile private var allowed: List<ByteArray>? = null
    val opened = LinkedBlockingQueue<HubPeer>()
    val inbox = LinkedBlockingQueue<Pair<HubPeer, JsonObject>>()

    init {
        thread(isDaemon = true, name = "hub-accept") {
            while (true) {
                val socket = server.accept()
                thread(isDaemon = true, name = "hub-conn") { serve(FrameConnection(socket)) }
            }
        }
    }

    fun offer(purpose: SessionPurpose, allowedPeers: List<ByteArray>?): String {
        val i = SessionInitiator(purpose, identity)
        allowed = allowedPeers
        initiator = i
        return i.qr()
    }

    private fun serve(conn: FrameConnection) {
        val hello = try { conn.receive() } catch (e: Exception) { conn.close(); return }
        val i = initiator
        if (hello.type != "hello" || i == null || hello.str("sid") != hex(readOffer(i.qr()).sessionId)) {
            conn.send(mapOf("t" to "error", "reason" to "unknown session")); conn.close(); return
        }
        initiator = null
        val result = try {
            i.finish(hello.bytes("response"), allowed)
        } catch (e: VultiException) {
            conn.send(mapOf("t" to "error", "reason" to "handshake")); conn.close(); return
        }
        conn.send(mapOf("t" to "finish", "finish" to B64.encode(result.finishMessage)))
        val peer = HubPeer(conn, result.session)
        opened.put(peer)
        try {
            while (true) {
                val f = conn.receive()
                if (f.type == "s") inbox.put(peer to Json.parseObject(String(peer.session.open(f.bytes("c")))))
            }
        } catch (e: Exception) {
            inbox.put(peer to mapOf("t" to "_closed"))
        }
    }

    fun expect(peer: HubPeer, type: String): JsonObject {
        while (true) {
            val (p, m) = inbox.next()
            if (p !== peer) continue // earlier connections going away
            if (m.type == type) return m
            if (m.type == "error" || m.type == "_closed") error("phone sent ${m.type} ${m["reason"] ?: ""} while hub expected $type")
        }
    }

    lateinit var share: KeyShare
    lateinit var vault: Vault
    lateinit var unlocked: UnlockedVault
    lateinit var roster: Map<Int, ByteArray>
    val log = VaultLog()
    val logLock = Any()

    fun pairOne(id: Int, setupId: ByteArray): HubPeer {
        val p = opened.next()
        expect(p, "confirmed")
        p.id = id
        p.send(mapOf("t" to "assigned", "device_id" to id, "setup_id" to B64.encode(setupId)))
        return p
    }

    fun runSetup(a: HubPeer, b: HubPeer, setupId: ByteArray) {
        val peers = mapOf(a.id to a, b.id to b)
        roster = mapOf(1 to identity.publicKey(), 2 to peers[2]!!.session.peerIdentity(), 3 to peers[3]!!.session.peerIdentity())
        val rosterJson = roster.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) }
        peers.values.forEach { it.send(mapOf("t" to "roster", "devices" to rosterJson)) }

        val dkg = SetupSession(1u, setupId)
        val dealings = mutableMapOf(1 to dkg.dealing())
        val sharesForMe = mutableMapOf<UByte, ByteArray>(1u.toUByte() to dkg.shareFor(1u))
        val readyKeys = mutableMapOf<Int, ByteArray>()
        var relayed = 0
        var finalized: KeyShare? = null
        while (readyKeys.size < 2) {
            val (p, m) = inbox.next()
            when (m.type) {
                "relay" -> {
                    val to = (m["to"] as Number).toInt()
                    @Suppress("UNCHECKED_CAST")
                    peers.getValue(to).send(mapOf("t" to "relay", "from" to p.id, "m" to (m["m"] as JsonObject)))
                    relayed++
                }
                "dealing" -> {
                    dealings[p.id] = m.bytes("dealing")
                    if (dealings.size == 3) {
                        val all = dealings.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) }
                        peers.values.forEach { it.send(mapOf("t" to "dealings", "dealings" to all)) }
                        peers.values.forEach { it.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(dkg.shareFor(it.id.toUByte())))) }
                    }
                }
                "share" -> {
                    sharesForMe[p.id.toUByte()] = m.bytes("share")
                    if (sharesForMe.size == 3) finalized = dkg.finalize(listOf(1, 2, 3).map { dealings.getValue(it) }, sharesForMe)
                }
                "ready" -> readyKeys[p.id] = m.bytes("vault_key")
                "error", "_closed" -> error("phone ${p.id} sent ${m.type} ${m["reason"] ?: ""}")
            }
        }
        share = finalized ?: error("hub never got all shares")
        check(relayed == 5, "Mac relayed 5 peer-link messages (offer, response, finish, 2 shares): $relayed")
        check(readyKeys.values.all { it.contentEquals(share.vaultPublicKey()) }, "both phones' ready vault_key equals the Mac's")
        val created = createVaultUnlocked(share)
        vault = created.vault
        unlocked = created.unlocked
        val vaultB64 = B64.encode(vault.toBytes())
        peers.values.forEach { it.send(mapOf("t" to "vault", "vault" to vaultB64)) }
        peers.values.forEach { it.send(mapOf("t" to "done")); it.conn.close() }
    }

    fun others() = listOf(roster.getValue(2), roster.getValue(3))

    fun entries(): List<Entry> = synchronized(logLock) { unlocked.reconcile(vault, log, nowSeconds().toULong()).entries }

    /** The Mac's side of an open link, written from the document. */
    inner class HubLink(val p: HubPeer) {
        @Volatile var ended: String? = null
        @Volatile var deltas = 0
        init {
            // The Mac's side of "every 20 s of silence send ping" (300 ms in this test).
            thread(isDaemon = true, name = "hub-ping") {
                while (ended == null) { Thread.sleep(300); if (ended == null) try { ping() } catch (_: Exception) {} }
            }
            p.send(mapOf("t" to "summary", "summary" to B64.encode(synchronized(logLock) { log.summary() })))
            thread(isDaemon = true, name = "hub-link") {
                while (ended == null) {
                    val (from, m) = inbox.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (from !== p) continue
                    when (m.type) {
                        "summary" -> p.send(mapOf("t" to "delta", "delta" to B64.encode(synchronized(logLock) { log.deltaFor(m.bytes("summary")) })))
                        "delta" -> {
                            val changed = synchronized(logLock) {
                                log.apply(vault, m.bytes("delta"))
                                val before = log.summary()
                                unlocked.reconcile(vault, log, nowSeconds().toULong())
                                !before.contentEquals(log.summary())
                            }
                            deltas++
                            if (changed) p.send(mapOf("t" to "changed"))
                        }
                        "changed" -> p.send(mapOf("t" to "summary", "summary" to B64.encode(synchronized(logLock) { log.summary() })))
                        "bye" -> ended = "bye"
                        "_closed" -> ended = "closed"
                        "error" -> ended = "error ${m["reason"]}"
                    }
                }
            }
        }

        fun save(e: Entry) {
            val changed = synchronized(logLock) {
                val before = log.summary()
                log.add(unlocked.sealEntry(vault, e))
                unlocked.reconcile(vault, log, nowSeconds().toULong())
                !before.contentEquals(log.summary())
            }
            if (changed) p.send(mapOf("t" to "changed"))
        }

        fun bye() { p.send(mapOf("t" to "bye")); ended = "bye sent"; p.conn.close() }
        fun ping() = p.send(mapOf("t" to "ping"))
    }
}

/** A second host on the network that owns a different session. */
fun decoyHub(): InetSocketAddress {
    val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    thread(isDaemon = true, name = "decoy") {
        while (true) {
            val c = FrameConnection(server.accept())
            try { c.receive(); c.send(mapOf("t" to "error", "reason" to "unknown session")) } catch (_: Exception) {}
            c.close()
        }
    }
    return InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)
}

/** TCP proxy in front of a host, so tests can drop or freeze a connection. */
class Proxy(private val target: InetSocketAddress) {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val address = InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)
    private val sockets = mutableListOf<Socket>()
    @Volatile var frozen = false

    init {
        thread(isDaemon = true, name = "proxy") {
            while (true) {
                val a = try { server.accept() } catch (_: Exception) { break }
                val b = Socket(target.address, target.port)
                synchronized(sockets) { sockets += a; sockets += b }
                pipe(a, b); pipe(b, a)
            }
        }
    }

    private fun pipe(from: Socket, to: Socket) = thread(isDaemon = true, name = "pipe") {
        val buf = ByteArray(8192)
        try {
            while (true) {
                val n = from.getInputStream().read(buf)
                if (n < 0) break
                while (frozen) Thread.sleep(10)
                to.getOutputStream().write(buf, 0, n); to.getOutputStream().flush()
            }
        } catch (_: Exception) {}
        try { to.shutdownOutput() } catch (_: Exception) {}
    }

    /** The Wi-Fi drops: every connection through the proxy is reset. */
    fun drop() = synchronized(sockets) { sockets.forEach { try { it.setSoLinger(true, 0); it.close() } catch (_: Exception) {} } }
    fun close() { drop(); server.close() }
}

fun login(host: String, user: String, pw: String, quick: Boolean = true, at: Long = nowSeconds()) =
    Entry(newEntryId(), host, user, pw, "", quick, at.toULong(), at.toULong(), false)

fun same(a: List<Entry>, b: List<Entry>) = a.sortedBy { it.id } == b.sortedBy { it.id }

/** Host on [host], guest [guest]; returns both outcomes. */
fun hostAndJoin(host: Device, guest: Device): Pair<Outcome, Outcome> {
    host.qrs.clear()
    val h = host.async { it.host() }
    val qr = host.qrs.next()
    val g = guest.async { it.join(qr) }
    return h.next() to g.next()
}

// ------------------------------------------------------------------ main

fun main(args: Array<String>) {
    val rounds = args.firstOrNull()?.toIntOrNull() ?: 1
    try {
        listTests()
        for (r in 1..rounds) {
            println("---- round $r of $rounds")
            runAll()
        }
    } catch (e: Throwable) {
        e.printStackTrace(); println("FAIL  test aborted: $e"); exitProcess(1)
    }
    println(if (failures == 0) "all $checks checks passed" else "$failures of $checks check(s) FAILED")
    exitProcess(if (failures == 0) 0 else 1)
}

fun listTests() {
    val e = listOf(
        Entry("1", "b.com", "zed", "p", "", true, 30u, 50u, false),
        Entry("2", "A.com", "amy", "p", "", true, 20u, 60u, false),
        Entry("3", "c.org", "bob", "p", "", true, 10u, 40u, false),
        Entry("4", "b.com", "al", "p", "", true, 40u, 45u, false),
    )
    check(visibleEntries(e, "", Sort.NAME).map { it.id } == listOf("2", "4", "1", "3"), "Name sort: site then username, case-insensitive")
    check(visibleEntries(e, "", Sort.NEWEST).map { it.id } == listOf("4", "1", "2", "3"), "Newest sort: createdAt descending")
    check(visibleEntries(e, "", Sort.RECENT).map { it.id } == listOf("2", "1", "4", "3"), "Recently changed sort: updatedAt descending")
    check(visibleEntries(e, "B", Sort.NAME).map { it.id } == listOf("4", "1", "3"), "search matches site or username (b.com x2, bob)")
    check(visibleEntries(e, "  zz ", Sort.NAME).isEmpty(), "search with no match is empty")
    check(siteToHost("https://Login.Bank.com:443/x?y") == "login.bank.com" && siteToHost("bank.com") == "bank.com" &&
        siteToHost("not a site") == null && siteToHost("") == null && siteToHost("user@shop.example") == "shop.example",
        "site field parsing (scheme, port, path, userinfo, invalid)")
    check(QuickTier.decoysFor(0) == 16 && QuickTier.decoysFor(12) == 4 && QuickTier.decoysFor(13) == 19, "decoy padding to multiples of 16, at least 4")
    check(AutofillPolicy.site("app.vanadium.browser", listOf("accounts.bank.com", "ads.example"), listOf("https", "https")) == "accounts.bank.com",
        "autofill: site is the browser's top web domain")
    check(AutofillPolicy.site("com.evil.app", listOf("bank.com"), listOf("https")) == null,
        "autofill: a web domain from a non-browser app is not trusted")
    check(AutofillPolicy.site("com.android.chrome", listOf("bank.com"), listOf("http")) == null &&
        AutofillPolicy.site("com.android.chrome", listOf("localhost"), listOf("http")) == "localhost",
        "autofill: http only for localhost")
    check(AutofillPolicy.site("com.android.chrome", emptyList(), emptyList()) == null, "autofill: no web domain (native app view) -> nothing")
    check(pendingBanner(0) == null && pendingBanner(2) == "2 saved logins to review", "pending banner text")
}

fun runAll() {
    val net = LocalNet()
    val hub = TestHub()
    net.fixed += HubCandidate("Decoy", decoyHub())
    net.fixed += HubCandidate(hub.name, hub.address)
    val a = Device("Pixel A", net)
    val b = Device("Pixel B", net)
    val setupId = ByteArray(16).also { SecureRandom().nextBytes(it) }

    // ---- setup (Mac hosts; phones are guests) ----
    val qr1 = hub.offer(SessionPurpose.PAIR, null)
    val outA = a.async { it.setup(qr1) }
    val pA = hub.pairOne(2, setupId)
    val qr2 = hub.offer(SessionPurpose.PAIR, null)
    val outB = b.async { it.setup(qr2) }
    val pB = hub.pairOne(3, setupId)
    hub.runSetup(pA, pB, setupId)
    val resA = outA.next()
    val resB = outB.next()
    check(resA == Outcome.SetupDone(2) && resB == Outcome.SetupDone(3), "setup: phones become devices 2 and 3 ($resA, $resB)")
    check(a.stages.firstOrNull() == Stage.WAITING_FOR_OTHER_PHONE && b.stages.first() == Stage.CREATING_VAULT,
        "setup: first phone is told to wait for the other phone, second goes straight to creating")
    check(KeyShare.fromBytes(a.store.share!!).vaultPublicKey().contentEquals(hub.share.vaultPublicKey()) &&
        a.store.state!!.roster.getValue(3).contentEquals(b.identity.publicKey()) &&
        b.store.state!!.vault.contentEquals(hub.vault.toBytes()), "setup: shares, roster and vault stored")

    // Mac has one login before any unlock.
    val bank = login("bank.com", "alice", "hunter2", at = nowSeconds() - 100)
    synchronized(hub.logLock) { hub.log.add(hub.unlocked.sealEntry(hub.vault, bank)) }

    // ---- phone B as guest of the v2 Mac ----
    val unlockQr = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outU = b.async { it.join(unlockQr) }
    val pU = hub.opened.next()
    check(pU.session.peerIdentity().contentEquals(hub.roster.getValue(3)), "guest: session authenticates device 3 against the pinned roster")
    val challenge = hub.vault.unlockChallenge()
    pU.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    val partialMsg = hub.expect(pU, "partial")
    check(partialMsg["name"] == "Pixel B", "guest: partial carries the guest's name (${partialMsg["name"]})")
    val hubUnlocked = hub.vault.unlock(hub.share.publicShares(), listOf(hub.share.partialUnlock(challenge), partialMsg.bytes("partial")))
    check(hubUnlocked.openEntry(hub.unlocked.sealEntry(hub.vault, bank)).password == "hunter2", "guest: Mac unlocks with the phone's partial")
    pU.send(mapOf("t" to "partial", "partial" to B64.encode(hub.share.partialUnlock(challenge))))
    val resU = outU.next()
    check(resU is Outcome.Unlocked && b.asked == hub.name, "guest: phone is unlocked too, after asking \"Unlock with ${b.asked}?\" ($resU)")
    b.adopt(resU)
    val hubLink = hub.HubLink(pU)
    check(eventually { same(b.entries(), hub.entries()) && b.entries().any { it.password == "hunter2" } },
        "guest: initial sync gives the phone the Mac's list")
    check(b.link!!.linked && b.link!!.peerName == hub.name, "guest: phone shows Linked to ${b.link!!.peerName}")
    check(eventually { b.link!!.syncedAtMs > 0 }, "guest: phone records a sync time")

    // Mac edits -> changed -> phone sees it.
    val bank2 = bank.copy(password = "hunter3", updatedAt = bank.updatedAt + 10u)
    hubLink.save(bank2)
    check(eventually { b.entries().any { it.id == bank.id && it.password == "hunter3" } }, "link: an edit on the Mac appears on the phone (changed -> summary -> delta)")
    // Phone adds -> changed -> Mac sees it.
    val mail = b.vault!!.add("mail.example", "alice", "m41l", "")
    check(eventually { hub.entries().any { it.id == mail.id } }, "link: an add on the phone appears on the Mac")
    check(eventually { same(b.entries(), hub.entries()) }, "link: Mac and phone lists identical")
    // Ping keeps an idle link (fast config: ping 300 ms, lost after 1.2 s).
    Thread.sleep(2_000)
    check(b.link!!.linked, "link: idle for 2 s with pings (lost-after 1.2 s) stays linked")
    // Mac locks -> bye.
    hubLink.bye()
    check(eventually { !b.link!!.linked } && b.link!!.endReason == "bye received", "bye from the Mac: phone shows Not linked (${b.link!!.endReason})")
    check(!b.vault!!.isLocked && b.entries().isNotEmpty(), "bye: phone stays unlocked with its list")
    b.vault!!.add("late.example", "x", "y", "")
    check(b.entries().any { it.host == "late.example" }, "not linked: phone still saves while unlocked")
    b.lock()

    // ---- wrong challenge from the Mac ----
    b.asked = null
    val qrBad = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outBad = b.async { it.join(qrBad) }
    val pBad = hub.opened.next()
    pBad.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(hub.identity.publicKey()), "name" to hub.name))
    val err = hub.expect(pBad, "error")
    check(outBad.next() is Outcome.Failed && b.asked == null, "guest: a challenge that is not this vault's is refused before asking (${err["reason"]})")
    pBad.conn.close()

    // ---- the guest denies the Mac ----
    b.approve = false
    val qrDeny = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outD = b.async { it.join(qrDeny) }
    val pD = hub.opened.next()
    pD.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    hub.expect(pD, "denied")
    check(outD.next() == Outcome.Denied, "guest: denied sends {\"t\":\"denied\"} and no partial")
    b.approve = true

    // ---- unknown device QR ----
    val stranger = SessionInitiator(SessionPurpose.UNLOCK, SoftwareIdentity())
    check(b.engine.join(stranger.qr()) == Outcome.Failed("unknown device"), "guest: QR from a device outside the roster is refused")

    // ---- quick tier while locked (phone A) ----
    a.biometrics()
    a.quick.saveLocked("https://shop.example/login", "bob", "sh0p")
    a.biometrics()
    val usesBefore = a.key.uses
    check(a.quick.lookup("www.shop.example").map { it.password } == listOf("sh0p"), "locked Add: Get finds it on this phone straight away")
    check(a.key.uses - usesBefore == 1, "Get costs exactly one key operation")
    check(throws<NotApprovedException> { a.quick.lookup("shop.example") }, "Get needs a fresh approval every time")
    a.biometrics()
    check(a.quick.lookup("nothing.example").isEmpty(), "Get for an unknown site: None found")
    a.biometrics()
    a.quick.saveLocked("bank.com", "alice", "locked-pw") // would change the Mac's entry: becomes a pending save
    check(VaultLog.fromBytes(a.store.state!!.log).count() == 2uL, "both locked Adds went into the vault log as records")

    // ---- engine as host (A) with engine as guest (B) ----
    a.biometrics() // a phone host asks for biometrics before showing the QR
    val (hA, gB) = hostAndJoin(a, b)
    check(hA is Outcome.Unlocked && gB is Outcome.Unlocked, "phone host + phone guest: both unlocked ($hA / $gB)")
    a.adopt(hA); b.adopt(gB)
    check(a.link!!.peerName == "Pixel B" && b.link!!.peerName == "Pixel A", "both show Linked to the other's name")
    check(eventually { same(a.entries(), b.entries()) && a.entries().any { it.host == "late.example" } && a.entries().any { it.host == "shop.example" } },
        "both end with identical entries (A got B's, the locked shop.example save was accepted)")
    check(eventually { a.vault!!.contents.pending.size == 1 }, "the locked bank.com change is a pending save on the host")
    val pending = a.vault!!.contents.pending.firstOrNull()
    check(pending?.host == "bank.com" && pending.username == "alice", "pending save shows site and username")
    check(eventually { !a.quick.isDirty } && a.quick.rebuilds >= 1, "host rebuilt its quick store under the approval it gave for Show code")
    if (pending != null) a.vault!!.resolve(pending, SaveResolution.Update(updateTarget(pending.matches)!!))
    check(eventually { b.entries().any { it.id == bank.id && it.password == "locked-pw" } } && a.vault!!.contents.pending.isEmpty(),
        "Update on the host changes the password and reaches the guest")
    val gift = b.vault!!.add("gift.example", "carol", "g1ft", "notes")
    check(eventually { a.entries().any { it.id == gift.id && it.notes == "notes" } }, "an add on the guest appears on the host")
    a.vault!!.edit(a.vault!!.entry(gift.id)!!, "gift.example", "carol", "g1ft-2", "notes", true)
    check(eventually { b.entry(gift.id)?.password == "g1ft-2" }, "an edit on the host appears on the guest")
    b.vault!!.delete(b.vault!!.entry(gift.id)!!)
    check(eventually { a.vault!!.entry(gift.id) == null }, "a delete on the guest disappears on the host")
    check(eventually { same(a.entries(), b.entries()) }, "lists identical after edits on both sides")
    check(a.entries().first { it.id == bank.id }.createdAt == bank.createdAt, "edits keep createdAt")
    // The guest's quick store follows its list (B approved just before; A's window may be over).
    b.biometrics(); b.quick.noteEntries(b.entries()); b.quick.rebuildIfApproved()
    b.biometrics()
    check(b.quick.lookup("bank.com").map { it.password } == listOf("locked-pw"), "guest's rebuilt quick store has the updated password")
    b.biometrics()
    check(b.quick.lookup("gift.example").isEmpty(), "deleted entry is gone from the rebuilt quick store")
    // Quick store goes stale when the approval window has passed.
    Thread.sleep(2_100)
    b.vault!!.add("after.example", "d", "e", "")
    check(b.quick.isDirty, "after the approval window a change leaves the quick store dirty (rebuilt at next approval/unlock)")
    b.biometrics()
    check(b.quick.rebuildIfApproved() && !b.quick.isDirty, "the next approval rebuilds it")
    // Guest locks -> bye -> host not linked, still unlocked.
    b.lock()
    check(eventually { !a.link!!.linked } && a.link!!.endReason == "bye received", "guest locks: host shows Not linked (${a.link!!.endReason})")
    check(!a.vault!!.isLocked && a.entries().isNotEmpty(), "host stays unlocked")
    check(eventually { net.advertised.isEmpty() }, "host stopped advertising when the link ended")
    a.lock()

    // ---- dropped connection (Wi-Fi goes away) ----
    val proxied = dropTest(a, b, net, freeze = false)
    check(proxied, "dropped connection: both sides show Not linked, both stay unlocked")
    // ---- silent connection (no frames at all) ----
    check(dropTest(b, a, net, freeze = true), "silent connection: both sides time out to Not linked, both stay unlocked")

    // ---- host denied by the guest ----
    b.approve = false
    a.biometrics()
    val (hD, gD) = hostAndJoin(a, b)
    check(hD == Outcome.Denied && gD == Outcome.Denied, "phone host: guest denies -> both Denied ($hD / $gD)")
    check(eventually { net.advertised.isEmpty() }, "host stopped advertising after a denied unlock")
    b.approve = true

    // ---- unknown device connects to a phone host ----
    a.qrs.clear()
    val hU = a.async { it.host() }
    val hostQr = a.qrs.next()
    val strangerReply = run {
        val addr = net.advertised.getValue("Pixel A")
        val c = FrameConnection.connect(addr)
        val responder = SessionResponder(hostQr, SoftwareIdentity(), null)
        c.send(mapOf("t" to "hello", "sid" to hex(readOffer(hostQr).sessionId), "response" to B64.encode(responder.response())))
        c.receive().also { c.close() }
    }
    check(strangerReply.type == "error" && hU.next() == Outcome.Failed("unknown device"),
        "phone host: a device outside the roster gets error and the host reports unknown device")

    // ---- wrong session id at a phone host; host cancel ----
    a.qrs.clear()
    val hC = a.async { it.host() }
    a.qrs.next()
    val wrong = FrameConnection.connect(net.advertised.getValue("Pixel A"))
    wrong.send(mapOf("t" to "hello", "sid" to "00", "response" to ""))
    check(wrong.receive().type == "error", "phone host answers error for a session id it does not own")
    wrong.close()
    a.engine.cancel()
    check(hC.next() == Outcome.Cancelled && eventually { net.advertised.isEmpty() }, "host cancel: stops listening and advertising")

    // ---- device A unlocks as guest of the Mac too ----
    val qrA = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outA2 = a.async { it.join(qrA) }
    val pA2 = hub.opened.next()
    pA2.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    hub.expect(pA2, "partial")
    pA2.send(mapOf("t" to "partial", "partial" to B64.encode(hub.share.partialUnlock(challenge))))
    val oA2 = outA2.next()
    check(a.adopt(oA2), "device 2 unlocks with the Mac as well ($oA2)")
    val hubLink2 = hub.HubLink(pA2)
    check(eventually { same(a.entries(), hub.entries()) }, "the Mac catches up with everything the phones did (third device syncs at its next unlock)")
    a.link!!.bye()
    check(eventually { hubLink2.ended == "bye" }, "phone lock sends bye to the Mac")
    a.lock()
}

/** Unlock [host]/[guest] through a proxy, then break the connection. */
fun dropTest(host: Device, guest: Device, net: LocalNet, freeze: Boolean): Boolean {
    host.biometrics()
    host.qrs.clear()
    val h = host.async { it.host() }
    val qr = host.qrs.next()
    val proxy = Proxy(net.advertised.getValue(host.name))
    net.rewrite[host.name] = proxy.address
    val g = guest.async { it.join(qr) }
    val ok = host.adopt(h.next()) && guest.adopt(g.next())
    net.rewrite.remove(host.name)
    if (!ok) return false
    val synced = eventually { same(host.entries(), guest.entries()) }
    if (freeze) proxy.frozen = true else proxy.drop()
    val down = eventually(5_000) { !host.link!!.linked && !guest.link!!.linked }
    println("      ${if (freeze) "silent" else "dropped"}: host ${host.link!!.endReason}, guest ${guest.link!!.endReason}")
    val stillOpen = !host.vault!!.isLocked && !guest.vault!!.isLocked
    proxy.close()
    host.lock(); guest.lock()
    return synced && down && stillOpen && eventually { net.advertised.isEmpty() }
}
