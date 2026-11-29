// Desktop JVM test of the phone protocol engine (com.vulti.engine) over real
// loopback TCP, against docs/APP-PROTOCOL.md v3:
//  - setup: two engines pair with a test Mac written from the document;
//  - unlock as guest of the test Mac (a v3 host, also written from the doc):
//    the QR carries the vault name and the guest is approved once, at the scan;
//  - unlock with one engine hosting and the other as guest;
//  - live sync over the link in both directions, ping, bye, dropped and
//    silent connections, denied, unknown devices;
//  - vaults on a device: slots found by name only, fillers, one vault per
//    device, delete, the main vault with its inbox of locked saves, legacy
//    migration;
//  - the decoy vault: any other name opens it on host and guest, the real
//    vault decides what it shows and keeps it up to date on every device;
//  - rename vault: the test Mac hosts, both phones follow; cancel, the decoy,
//    the same slot, and a connection lost between `renamed` and `rename_done`;
//  - add device: the test Mac hosts, the phone that has the vault and a new
//    phone reshare with it; the lost phone's share stops working; the decoy;
//  - quick tier (Get, locked Add, rebuild), pending saves, list sort/search;
//  - items (cards, IDs, Wi-Fi, notes, SSH keys): save, sync, edit, reload,
//    decoy, never in the quick tier or a share;
//  - files: blobs asked for and sent in pieces over the link in both
//    directions, bad blobs dropped, delete, delete vault, list rules.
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
    /** The public half, X9.63 (what the app reads from the keystore certificate, with no approval). */
    val publicKey: ByteArray = (pair.public as ECPublicKey).let { byteArrayOf(4) + fixed32(it.w.affineX) + fixed32(it.w.affineY) }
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

/** The phone's files, in memory. Like the real ones it holds only opaque blobs by tag. */
class MemoryStore : DeviceStore {
    private var slots: MutableMap<String, ByteArray>? = null
    @Volatile var main: ByteArray? = null
    @Volatile var quick: ByteArray? = null
    @Volatile var quickWrites = 0
    private val items = LinkedHashMap<String, ByteArray>()
    @Volatile var legacy: LegacyVault? = null
    private var next = 0

    val slotCount: Int @Synchronized get() = slots?.size ?: 0
    val inboxCount: Int @Synchronized get() = items.size

    @Synchronized override fun hasSlots() = slots != null
    @Synchronized override fun createSlots(files: Map<String, ByteArray>) { if (slots == null) slots = files.toMutableMap() }
    @Synchronized override fun readSlot(tag: String) = slots!![tag]
    @Synchronized override fun writeSlot(tag: String, blob: ByteArray) { slots!![tag] = blob }
    @Synchronized override fun deleteSlot(tag: String) { slots!!.remove(tag) }
    @Synchronized override fun deleteAllSlots() { slots = null }
    override fun loadMain() = main
    override fun saveMain(vault: ByteArray?) { main = vault }
    override fun loadQuick() = quick
    @Synchronized override fun saveQuick(bytes: ByteArray?) { quick = bytes; quickWrites++ }
    @Volatile var passkeys: ByteArray? = null
    override fun loadPasskeys() = passkeys
    override fun savePasskeys(bytes: ByteArray?) { passkeys = bytes }
    @Synchronized override fun inbox(): Map<String, ByteArray> = items.toMap()
    /** The unsynced notes, by item id, and when each item was added. */
    val notes = LinkedHashMap<String, ByteArray>()
    private val times = HashMap<String, Long>()
    private var clock = 0L
    val noteCount: Int @Synchronized get() = notes.size
    @Synchronized override fun addInbox(item: ByteArray) = addInbox(item, null)
    @Synchronized override fun addInbox(item: ByteArray, note: ByteArray?) {
        val id = "item${next++}"
        items[id] = item
        // Never two at the same time, so "newest first" is the order they were saved in.
        clock = maxOf(System.currentTimeMillis(), clock + 1)
        times[id] = clock
        if (note != null) notes[id] = note
    }
    @Synchronized override fun removeInbox(id: String) { items.remove(id); notes.remove(id); times.remove(id) }
    @Synchronized override fun inboxNotes(): Map<String, ByteArray> = notes.toMap()
    @Synchronized override fun inboxTime(id: String) = times[id] ?: 0L
    @Volatile var membership: ByteArray? = null
    override fun loadMembership() = membership
    override fun saveMembership(bytes: ByteArray?) { membership = bytes }
    @Volatile var shared: ByteArray? = null
    @Volatile var sharedQuick: ByteArray? = null
    @Volatile var pkg: ByteArray? = null
    override fun loadShared() = shared
    override fun saveShared(vault: ByteArray?) { shared = vault }
    override fun loadSharedQuick() = sharedQuick
    override fun saveSharedQuick(bytes: ByteArray?) { sharedQuick = bytes }
    override fun loadPackage() = pkg
    override fun savePackage(bytes: ByteArray?) { pkg = bytes }
    @Volatile var mainRoster: ByteArray? = null
    @Volatile var devicePackage: ByteArray? = null
    @Volatile var waitingShare: ByteArray? = null
    override fun loadMainRoster() = mainRoster
    override fun saveMainRoster(bytes: ByteArray?) { mainRoster = bytes }
    override fun loadDevicePackage() = devicePackage
    override fun saveDevicePackage(bytes: ByteArray?) { devicePackage = bytes }
    override fun loadWaitingShare() = waitingShare
    override fun saveWaitingShare(bytes: ByteArray?) { waitingShare = bytes }
    @Volatile var activity: ByteArray? = null
    override val keepsActivity get() = true
    override fun loadActivity() = activity
    override fun saveActivity(bytes: ByteArray?) { activity = bytes }
    override fun legacyVault() = legacy?.vault
    override fun loadLegacy() = legacy
    override fun deleteLegacy() { legacy = null }

    /** The blobs directory. */
    val blobs = ConcurrentHashMap<String, ByteArray>()
    override fun hasBlob(id: String) = blobs.containsKey(id)
    override fun readBlob(id: String) = blobs[id]
    override fun writeBlob(id: String, blob: ByteArray) { blobs[id] = blob }
    override fun deleteBlob(id: String) { blobs.remove(id) }
    override fun deleteAllBlobs() { blobs.clear() }
}

var failures = 0
var checks = 0
fun check(ok: Boolean, what: String) {
    checks++
    println((if (ok) "ok    " else "FAIL  ") + what)
    if (!ok) failures++
}

fun <T> LinkedBlockingQueue<T>.next(): T = poll(30, TimeUnit.SECONDS) ?: error("timed out waiting")

/** Waits until [value] has stayed the same for [quietMs] (more packages may still be on their way from a second host). */
fun settled(quietMs: Long = 1_000, timeoutMs: Long = 10_000, value: () -> ByteArray?) {
    val end = System.currentTimeMillis() + timeoutMs
    var last = value()
    var since = System.currentTimeMillis()
    while (System.currentTimeMillis() < end) {
        Thread.sleep(100)
        val now = value()
        if (!(now contentEquals last)) { last = now; since = System.currentTimeMillis() }
        else if (System.currentTimeMillis() - since >= quietMs) return
    }
}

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

    // Automatic sync: instances with TXT auto=1. They are `_vulti._tcp` like any
    // host, so a QR guest's finder sees them too (and must get past them).
    val autoAds = ConcurrentHashMap<String, InetSocketAddress>()
    private val browsers = java.util.concurrent.CopyOnWriteArrayList<Pair<(SyncInstance) -> Unit, (String) -> Unit>>()
    fun syncAdvertiser() = object : SyncAdvertiser {
        var mine: String? = null
        override fun start(instance: String, port: Int) {
            val a = InetSocketAddress(InetAddress.getLoopbackAddress(), port)
            mine = instance; autoAds[instance] = a; advertised[instance] = a
            browsers.forEach { it.first(SyncInstance(instance, a)) }
        }
        override fun stop() {
            val n = mine ?: return
            mine = null; autoAds.remove(n); advertised.remove(n)
            browsers.forEach { it.second(n) }
        }
    }
    fun syncBrowser() = object : SyncBrowser {
        var mine: Pair<(SyncInstance) -> Unit, (String) -> Unit>? = null
        override fun start(found: (SyncInstance) -> Unit, lost: (String) -> Unit) {
            val p = found to lost
            mine = p; browsers.add(p)
            autoAds.forEach { (n, a) -> found(SyncInstance(n, a)) }
        }
        override fun stop() { mine?.let { browsers.remove(it) }; mine = null }
    }
}

val fast = EngineConfig(helloTimeoutMs = 5_000, pingMs = 300, deadMs = 1_200, bindAddress = InetAddress.getLoopbackAddress(), autoYieldMs = 300, autoRetryMs = 500)

/** One phone: identity, store, engine, a scripted user, quick tier. */
class Device(val name: String, net: LocalNet, windowMs: Long = 2_000) {
    val identity = SoftwareIdentity()
    val store = MemoryStore()
    /** The host's name from "Unlocking with <name>". */
    @Volatile var unlockingWith: String? = null
    @Volatile var finding: String? = null
    /** The new name from "Renaming vault / New name: <name>". */
    @Volatile var renaming: String? = null
    /** "Adding a phone" (the phone that has the vault) and "Adding this phone" (the new phone) were shown. */
    @Volatile var adding = false
    @Volatile var addingHere = false
    @Volatile var qr: String? = null
    val qrs = LinkedBlockingQueue<String>()
    /** Add device, host: the codes for step 1 and step 2, in order. */
    val addQrs = LinkedBlockingQueue<Pair<Int, String>>()
    /** Export emergency key, host: the two codes, in order; guest: the host's name from "Making an emergency key". */
    val emergencyQrs = LinkedBlockingQueue<Pair<Int, String>>()
    /** Add vault, host: the setup codes, in order (step to code). */
    val setupQrs = LinkedBlockingQueue<Pair<Int, String>>()
    @Volatile var makingKeyFor: String? = null
    /** Add device, survivor: the host's name from "Now scan <host> with the new device". */
    @Volatile var addingFor: String? = null
    val stages = mutableListOf<Stage>()
    var engine: Engine
    val key = WindowKey(windowMs = windowMs)
    val vaults = Vaults(store, key)
    val quick = QuickTier(vaults, key, authWindowMs = windowMs, publicKey = { key.publicKey })
    var vault: VaultSession? = null
    var link: Link? = null
    /** Automatic sync: links it made, and what it told the app. */
    val autoLinks = java.util.concurrent.CopyOnWriteArrayList<Link>()
    @Volatile var deviceSynced = 0
    @Volatile var memberUpdated = 0
    @Volatile var noLongerShared = 0
    val auto = AutoSync(identity, vaults, net.syncAdvertiser(), net.syncBrowser(), name, object : AutoSyncListener {
        override fun onLink(link: Link) { autoLinks.add(link) }
        override fun onDeviceSynced(atMs: Long) { deviceSynced++ }
        override fun onMemberUpdated(atMs: Long) { memberUpdated++ }
        override fun onNoLongerShared() { noLongerShared++ }
    }, fast, { key.publicKey })
    init { if (System.getenv("AUTO_LOG") != null) auto.log = { println("      [$name] $it") } }
    /** The auto links that are up now. */
    fun liveAutoLinks() = autoLinks.filter { it.linked }
    /** How many times the user was asked for biometrics. */
    @Volatile var approvals = 0
    /** Share host: the names "Share with <name>?" asked about. */
    val asked = LinkedBlockingQueue<String>()
    /** Share guest: how often "Get shared logins?" was asked. */
    @Volatile var shareAsks = 0
    /** Share guest: answer this many approvals as if they had lapsed (Yes, but the key's window is over). */
    @Volatile var staleApprovals = 0
    /** Every join picture this device was given, in order. */
    val joins = java.util.concurrent.CopyOnWriteArrayList<JoinProgress>()

    init {
        vaults.ensureSlots() // the app does this when it starts
        engine = Engine(identity, vaults, net.finder, net.advertiser(), name, object : EngineListener {
            override fun onStage(stage: Stage) { synchronized(stages) { stages.add(stage) } }
            override fun onFinding(device: String) { finding = device }
            override fun onUnlocking(peerName: String) { unlockingWith = peerName }
            override fun onRenaming(newName: String) { renaming = newName }
            override fun onAdding(hostName: String) { adding = true; addingFor = hostName }
            override fun onAddQr(step: Int, qr: String) { addQrs.put(step to qr) }
            override fun onAddingThisPhone() { addingHere = true }
            override fun onJoin(progress: JoinProgress) { joins.add(progress) }
            override fun onEmergencyQr(step: Int, qr: String) { emergencyQrs.put(step to qr) }
            override fun onSetupQr(step: Int, devices: Int, qr: String) { setupQrs.put(step to qr) }
            override fun onMakingKey(hostName: String) { makingKeyFor = hostName }
            override fun onQr(qr: String) { this@Device.qr = qr; qrs.put(qr) }
            override fun onShareAsk(name: String) { asked.put(name) }
            // "Get shared logins?" when the package arrives; the first [staleApprovals] answers come with a lapsed approval.
            override fun onShareApproval() {
                shareAsks++
                if (staleApprovals > 0) { staleApprovals--; approvals++ } else biometrics()
                engine.approveShare(true)
            }
        }, fast, quick, { key.publicKey })
    }

    /** What the app does with a scanned code: one approval, what the name in the QR finds here, then answer. */
    fun scan(text: String) = async {
        val s = readScan(text)
        biometrics()
        it.answer(s, vaults.locate(s.vaultName))
    }

    /** What the app does for Unlock: the typed name, one approval, then host the QR. */
    fun host(vaultName: String) = async {
        biometrics()
        it.host(vaults.locate(vaultName))
    }

    /** Settings, Add device: one approval, the vault found again under its name, then host both codes. */
    fun addDevice(vaultName: String) = async {
        biometrics()
        it.addDevice(vaults.locate(vaultName))
    }

    /** What the app does with a scanned share QR: readScan, then the session; the approval comes with the package (onShareApproval). */
    fun shareScan(text: String) = async {
        val s = readScan(text)
        if (s.purpose != SessionPurpose.SHARE || s.vaultName.isNotEmpty()) error("not a share code")
        it.joinShare(s.qr)
    }

    /** Settings, Sharing, Share with a phone: host the share QR from the unlocked vault. */
    fun hostShare() = async { it.hostShare(vault!!) }

    /** What is in this phone's decoy slot (costs an approval), or null. */
    fun decoyStored(): VaultState? {
        biometrics()
        val at = vaults.locate("not a name anyone uses")
        return (if (at.isDecoy) at.slot.state else at.decoy?.state).also { at.close() }
    }

    /** This phone's stored state of the vault with that name (costs an approval), or null. */
    fun stored(vaultName: String): VaultState? {
        biometrics()
        return vaults.slot(vaultName).let { s -> s.state.also { s.close() } }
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
            override fun onContents(contents: VaultContents) { quick.noteEntries(u.vault.vaultBytes, contents.entries); quick.rebuildIfApproved() }
        })
        u.link.start()
        auto.setUnlocked(u.vault, u.link)
        return true
    }

    fun lock() {
        link?.bye()
        vault?.lock()
        quick.locked()
        link = null; vault = null
        auto.setUnlocked(null)
    }

    fun entries() = vault?.contents?.entries ?: emptyList()
    fun entry(id: String) = vault?.entry(id)

    /** The user passes biometrics. */
    fun biometrics() { approvals++; key.authenticate(); quick.approved() }
}

// --------------------------------------------------------------- test Mac

class HubPeer(val conn: FrameConnection, val session: SecureSession) {
    var id = 0
    fun send(m: JsonObject) = synchronized(this) {
        conn.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(m).toByteArray()))))
    }
}

/** Device 1, written from the protocol document (v3). */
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

    /** What the Mac shows: the offer plus the vault's name. */
    fun offer(purpose: SessionPurpose, allowedPeers: List<ByteArray>?, vaultName: String = "main"): String {
        val i = SessionInitiator(purpose, identity)
        allowed = allowedPeers
        initiator = i
        return qrWithVault(i.qr(), vaultName)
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
    /** The vault's decoy vault, made at setup (step 11). */
    lateinit var decoyVault: Vault
    /** False: a Mac from before the decoy vault, which makes none and sends none. */
    var sendDecoy = true
    val log = VaultLog()
    val logLock = Any()
    /** The Mac's blob store. */
    val blobs = ConcurrentHashMap<String, ByteArray>()
    /** How the Mac answers `blob_want`: ok, none, wronghash, gap, slow (piece 0, then wait for [HubLink.resume]). */
    @Volatile var blobMode = "ok"

    /** Reconcile and do what follows it for files: drop gone blobs. Call with logLock held. */
    fun reconcile(): VaultContents =
        unlocked.reconcile(vault, log, nowSeconds().toULong()).also { c -> c.goneBlobs.forEach { blobs.remove(it) } }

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
        if (sendDecoy) {
            // Step 11: the decoy from the unlocked new vault, and its record (no ids) in the real log.
            decoyVault = unlocked.createDecoy(share)
            val t = nowSeconds().toULong()
            synchronized(logLock) { log.add(unlocked.sealEntry(vault, decoyEntry(DecoyState(decoyVault.toBytes(), emptyList(), t, t)))) }
            val decoyB64 = B64.encode(decoyVault.toBytes())
            peers.values.forEach { it.send(mapOf("t" to "vault", "vault" to vaultB64, "decoy" to decoyB64)) }
        } else {
            peers.values.forEach { it.send(mapOf("t" to "vault", "vault" to vaultB64)) }
        }
        peers.values.forEach { it.send(mapOf("t" to "done")); it.conn.close() }
    }

    fun others() = listOf(roster.getValue(2), roster.getValue(3))

    // ---- sharing, written from the document ("Sharing") ----

    /** The share QR: exactly `SessionInitiator(.share).qr()`, no vault name; any device may open it. */
    fun shareOffer(): String {
        val i = SessionInitiator(SessionPurpose.SHARE, identity)
        allowed = null
        initiator = i
        return i.qr()
    }

    fun sharedState(): SharedState? = synchronized(logLock) { reconcile().shared }

    /** Saved like an edited entry: updatedAt = max(now, old + 1); created (createdAt = now) on the first change. Call with logLock held. */
    private fun saveShared(next: SharedState) {
        val old = reconcile().shared
        val t = nowSeconds().toULong()
        log.add(unlocked.sealEntry(vault, sharedEntry(next.copy(updatedAt = maxOf(t, (old?.updatedAt ?: 0u) + 1u)))))
        reconcile()
    }

    fun changeShared(change: (SharedState) -> SharedState) = synchronized(logLock) {
        val t = nowSeconds().toULong()
        saveShared(change(reconcile().shared ?: SharedState(false, emptyList(), emptyList(), t, t)))
    }

    /** The saves of the last `share_hello`, as sent. */
    @Volatile var lastSaves: List<ByteArray> = emptyList()

    /**
     * Steps 1-4 as the owner's device, for one guest [p]: who it is decides;
     * [share] is the owner's answer for a new phone; [seq] goes in the package.
     * Returns "shared", "denied" or "removed".
     */
    fun serveShare(p: HubPeer, share: Boolean = true, seq: Long = nowSeconds(), version: Long? = null): String {
        val hello = expect(p, "share_hello")
        val key = hello.bytes("key")
        val memberId = hello.str("member")
        // Checked first: a member of another vault is denied, and nothing is taken in.
        if (memberId.isNotEmpty() && (hello["mark"] as? String ?: "") != docMark(vault.toBytes())) {
            lastSaves = emptyList()
            p.send(mapOf("t" to "share_denied")); p.conn.close(); return "denied"
        }
        lastSaves = (hello["saves"] as List<*>).map { B64.decode(it as String) }
        val t = nowSeconds().toULong()
        val st = sharedState() ?: SharedState(false, emptyList(), emptyList(), t, t)
        val found = st.members.firstOrNull { it.id == memberId }
        val member = when {
            found != null && found.identity.contentEquals(p.session.peerIdentity()) && found.key.contentEquals(key) -> {
                synchronized(logLock) {
                    var ids = st.ids
                    for (save in lastSaves) {
                        if (save.size > 65_536) continue
                        log.add(save)
                        if (!st.all) ids = ids + acceptedEntryId(save)
                    }
                    saveShared(st.copy(ids = ids.distinct()))
                }
                found
            }
            memberId.isEmpty() -> {
                if (!share) { p.send(mapOf("t" to "share_denied")); p.conn.close(); return "denied" }
                val m = SharedMember(newEntryId(), hello.str("name"), "phone", key, p.session.peerIdentity(), 0u, t)
                synchronized(logLock) { saveShared(st.copy(members = st.members.filter { !it.identity.contentEquals(m.identity) } + m)) }
                m
            }
            else -> { p.send(mapOf("t" to "share_removed")); p.conn.close(); return "removed" }
        }
        val pkg = SharePackage(vault.toBytes(), roster.map { (k, v) -> k.toUByte() to v }.toMap(), name, member.id, seq.toULong(),
            sharedLogins(sharedState()!!, entries()), (version ?: synchronized(logLock) { log.version().toLong() }).toULong())
        p.send(mapOf("t" to "share_package", "package" to B64.encode(sealSharePackage(member.key, pkg))))
        expect(p, "share_done")
        p.conn.close()
        return "shared"
    }

    fun entries(): List<Entry> = synchronized(logLock) { reconcile().entries }

    /** The Mac's side of an open link, written from the document. */
    inner class HubLink(val p: HubPeer) {
        @Volatile var ended: String? = null
        @Volatile var deltas = 0
        /** Every id the phone asked for, in order (an id twice = asked twice). */
        val wanted = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** Ids the Mac has finished answering. */
        val answered = java.util.concurrent.CopyOnWriteArrayList<String>()
        /** Pieces received from the phone, by blob id. */
        val piecesIn = ConcurrentHashMap<String, Int>()
        private val asked = HashSet<String>()
        private val incoming = HashMap<String, java.io.ByteArrayOutputStream>()
        /** The blob whose pieces are coming in; a piece of another one before its last piece = mixed. */
        private var inProgress: String? = null
        @Volatile var mixed = false
        /** On the first piece of a blob from the phone, send `changed`, and note whether its `summary` came before the last piece. */
        @Volatile var changedOnFirstPiece = false
        private var awaitingSummary = false
        @Volatile var summaryDuringBlob: Boolean? = null
        /** Slow mode: piece 0 has gone out; the rest waits for [resume]. */
        @Volatile var slowStarted = false
        val resume = java.util.concurrent.CountDownLatch(1)
        /** Blobs go out on their own thread, in the order asked, so the Mac keeps reading meanwhile. */
        private val sender = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "hub-blobs").apply { isDaemon = true } }

        /** A whole blob in pieces of at most 262144 bytes. */
        fun sendBlob(id: String, blob: ByteArray, seqs: (Int) -> Int = { it }) {
            val pieces = blob.toList().chunked(262_144).map { it.toByteArray() }
            pieces.forEachIndexed { i, piece ->
                p.send(mapOf("t" to "blob", "id" to id, "seq" to seqs(i), "last" to (i == pieces.size - 1), "data" to B64.encode(piece)))
            }
        }

        private fun answer(id: String) {
            val blob = blobs[id]
            try {
                when {
                    blob == null || blobMode == "none" -> p.send(mapOf("t" to "blob_none", "id" to id))
                    blobMode == "wronghash" -> sendBlob(id, blob.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
                    blobMode == "slow" -> {
                        p.send(mapOf("t" to "blob", "id" to id, "seq" to 0, "last" to false, "data" to B64.encode(blob.copyOfRange(0, 262_144))))
                        slowStarted = true
                        resume.await(30, TimeUnit.SECONDS)
                        sendBlob(id, blob.copyOfRange(262_144, blob.size)) { it + 1 }
                    }
                    blobMode == "gap" -> {
                        val half = blob.size / 2
                        p.send(mapOf("t" to "blob", "id" to id, "seq" to 0, "last" to false, "data" to B64.encode(blob.copyOfRange(0, half))))
                        p.send(mapOf("t" to "blob", "id" to id, "seq" to 2, "last" to true, "data" to B64.encode(blob.copyOfRange(half, blob.size))))
                    }
                    else -> sendBlob(id, blob)
                }
            } catch (_: Exception) {}
            answered.add(id)
        }

        private fun askForMissing(c: VaultContents) {
            val ids = c.blobs.filter { !blobs.containsKey(it) && asked.add(it) }
            ids.chunked(64).forEach { p.send(mapOf("t" to "blob_want", "ids" to it)) }
        }

        private fun receive(m: JsonObject) {
            val id = m.str("id")
            if (id !in asked) return
            val p0 = inProgress
            if (p0 != null && p0 != id) mixed = true
            inProgress = id
            val buf = incoming.getOrPut(id) { java.io.ByteArrayOutputStream() }
            val n = piecesIn.merge(id, 1, Int::plus)!!
            if ((m["seq"] as Number).toInt() != n - 1) { piecesIn[id] = -1000; return }
            if (n == 1 && m["last"] != true && changedOnFirstPiece) {
                changedOnFirstPiece = false
                awaitingSummary = true
                p.send(mapOf("t" to "changed"))
            }
            buf.write(m.bytes("data"))
            if (m["last"] == true) {
                inProgress = null
                val blob = incoming.remove(id)!!.toByteArray()
                if (fileBlobId(blob) == id) blobs[id] = blob
            }
        }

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
                    // A reply can meet a phone that has just said bye; keep reading to see it.
                    try { when (m.type) {
                        "summary" -> {
                            if (awaitingSummary) { awaitingSummary = false; summaryDuringBlob = inProgress != null }
                            p.send(mapOf("t" to "delta", "delta" to B64.encode(synchronized(logLock) { log.deltaFor(m.bytes("summary")) })))
                        }
                        "delta" -> {
                            val (changed, c) = synchronized(logLock) {
                                log.apply(vault, m.bytes("delta"))
                                val before = log.summary()
                                val c = reconcile()
                                !before.contentEquals(log.summary()) to c
                            }
                            deltas++
                            if (changed) p.send(mapOf("t" to "changed"))
                            askForMissing(c)
                        }
                        "blob_want" -> (m["ids"] as List<*>).forEach { id -> wanted.add(id as String); sender.execute { answer(id) } }
                        "blob" -> receive(m)
                        "changed" -> p.send(mapOf("t" to "summary", "summary" to B64.encode(synchronized(logLock) { log.summary() })))
                        "bye" -> ended = "bye"
                        "_closed" -> ended = "closed"
                        "error" -> ended = "error ${m["reason"]}"
                    } } catch (_: java.io.IOException) {}
                }
            }
        }

        fun save(e: Entry) {
            val changed = synchronized(logLock) {
                val before = log.summary()
                log.add(unlocked.sealEntry(vault, e))
                reconcile()
                !before.contentEquals(log.summary())
            }
            if (changed) p.send(mapOf("t" to "changed"))
        }

        /** The Mac adds a file: the blob into its store first, then the entry. */
        fun addFile(label: String, bytes: ByteArray): Entry {
            val sealed = sealFile(bytes)
            blobs[sealed.blobId] = sealed.blob
            val t = nowSeconds().toULong()
            val e = Entry(newEntryId(), "", "", "", "", false, t, t, false,
                FileRef(label, "$label.pdf", "application/pdf", bytes.size.toULong(), sealed.blobId, sealed.key))
            save(e)
            return e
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

fun same(a: List<Entry>, b: List<Entry>) = a.sortedBy { it.id }.map(::comparable) == b.sortedBy { it.id }.map(::comparable)

/** Entries compared by value: a data class compares its ByteArrays (a passkey's) by reference. */
fun comparable(e: Entry): Any = e.copy(passkey = null) to e.passkey?.let {
    listOf(it.rpId, hex(it.credentialId), hex(it.userHandle), it.userName, it.userDisplayName, hex(it.privateKey), it.createdAt)
}

/** Host on [host], guest [guest]; returns both outcomes. */
fun hostAndJoin(host: Device, guest: Device, vaultName: String = "main"): Pair<Outcome, Outcome> {
    host.qrs.clear()
    val h = host.host(vaultName)
    val qr = host.qrs.next()
    val g = guest.scan(qr)
    return h.next() to g.next()
}

/** Two phones set up a vault with [hub] as the Mac. */
fun setupVault(hub: TestHub, a: Device, b: Device, vaultName: String): Pair<Outcome, Outcome> {
    val setupId = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val outA = a.scan(hub.offer(SessionPurpose.PAIR, null, vaultName))
    val pA = hub.pairOne(2, setupId)
    val outB = b.scan(hub.offer(SessionPurpose.PAIR, null, vaultName))
    val pB = hub.pairOne(3, setupId)
    hub.runSetup(pA, pB, setupId)
    return outA.next() to outB.next()
}

fun randomBytes(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }

/**
 * What the decoy vault in [d]'s decoy slot shows, read from the stored blob
 * alone (no link, so nothing another device holds can be in it). Opened the
 * way the real vault does it, here with the Mac's unlocked real vault.
 */
fun decoyShows(hub: TestHub, d: Device): List<Entry>? {
    val st = d.decoyStored() ?: return null
    val v = Vault.fromBytes(st.vault)
    return try {
        hub.unlocked.openDecoy(v).reconcile(v, VaultLog.fromBytes(st.log), nowSeconds().toULong()).entries
    } catch (e: VultiException) { null }
}

/** [d] scans the Mac's unlock code; both end unlocked and linked. */
fun unlockWithHub(hub: TestHub, d: Device, vaultName: String = "main"): TestHub.HubLink {
    val out = d.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), vaultName))
    val p = hub.opened.next()
    val challenge = hub.vault.unlockChallenge()
    p.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    hub.expect(p, "partial")
    p.send(mapOf("t" to "partial", "partial" to B64.encode(hub.share.partialUnlock(challenge))))
    val o = out.next()
    if (!d.adopt(o)) error("unlock with the Mac failed: $o")
    return hub.HubLink(p)
}

// ------------------------------------------------------------------ main

fun main(args: Array<String>) {
    val rounds = args.firstOrNull()?.toIntOrNull() ?: 1
    try {
        listTests()
        // `auto`: only the automatic-sync checks (quicker while working on them).
        if (args.firstOrNull() == "auto") autoSyncTest(LocalNet().also { it.fixed += HubCandidate("Decoy", decoyHub()) })
        else {
        healthTest()
        photoTests()
        for (r in 1..rounds) {
            println("---- round $r of $rounds")
            runAll()
        }
        }
    } catch (e: Throwable) {
        e.printStackTrace(); println("FAIL  test aborted: $e"); exitProcess(1)
    }
    println(if (failures == 0) "all $checks checks passed" else "$failures of $checks check(s) FAILED")
    exitProcess(if (failures == 0) 0 else 1)
}

/**
 * Password health (docs/APP-UI.md "Password health"): the core's analysis
 * through the bindings, and the breach check with an injected fetch (never
 * the network): only five-hex prefixes asked for, failures quiet, nothing
 * kept after clear (lock).
 */
fun healthTest() {
    val now = nowSeconds()
    val day = 86_400L
    val strong = generatePassword(defaultPasswordStyle())
    val code = totpFromSecret("JBSWY3DPEHPK3PXP", "code.example", "me")
    val reusedA = login("a.example", "me", "hT8@qL2!zR5w", at = now)
    val reusedB = login("b.example", "me", "hT8@qL2!zR5w", at = now - 400 * day)
    val weak = login("weak.example", "me", "Summer2024!", at = now - 10 * day)
    val fine = login("fine.example", "me", strong, at = now).copy(totp = code)
    val note = login("", "", "", at = now).copy(notes = "a note")
    val codeAlone = login("otp.example", "me", "", at = now).copy(totp = code)
    val entries = listOf(reusedA, reusedB, weak, fine, note, codeAlone)

    val r = passwordHealth(entries, now.toULong(), emptyMap())
    check(r.checked == 4u, "health: logins only, not a note or a code saved alone")
    check(r.logins.map { it.id }.toSet() == setOf(reusedA.id, reusedB.id, weak.id), "health: a generated password with a code has nothing wrong")
    check(r.reused == 2u && r.logins.first { it.id == reusedA.id }.reused == 2u, "health: reused, the same password on two logins")
    val w = r.logins.first { it.id == weak.id }.weak
    check(r.weak == 1u && w?.contains("guessing it takes") == true, "health: Summer2024! is weak ($w)")
    check(r.old == 1u && r.logins.first { it.id == reusedB.id }.old, "health: old after ${healthOldAfterDays()} days unchanged")
    check(r.noTotp == 3u && r.atRisk == 3u, "health: no one-time code on 3; a missing code alone is not at risk")
    check(changePasswordUrl("login.bank.com") == "https://login.bank.com/" && changePasswordUrl("") == null &&
        changePasswordUrl("evil.com/x") == null, "health: Change password on site opens https://<host>/ only")

    val prefixes = breachPrefixes(entries)
    check(prefixes.size == 3 && prefixes.all(BreachCheck::isPrefix), "breach check: one five-hex prefix per distinct password")
    val sha = java.security.MessageDigest.getInstance("SHA-1").digest(weak.password.toByteArray()).joinToString("") { "%02X".format(it) }
    val weakPrefix = sha.take(5)
    val strongPrefix = breachPrefixes(listOf(fine)).single()
    val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
    var failing = setOf(strongPrefix)
    val fetch: (String) -> String = { p ->
        asked += p
        if (p in failing) throw java.io.IOException("offline")
        if (p == weakPrefix) "0018A45C4D1DEF81644B54AB7F969B88D65:0\r\n${sha.drop(5)}:1234\r\n" else "0000000000000000000000000000000000A:0\r\n"
    }
    val got = BreachCheck.ranges(prefixes + listOf("NOTHEX", "5BAA61"), fetch = fetch)
    check(asked.toSet() == prefixes.toSet() && asked.size == 3, "breach check: only the five-character prefixes are asked for, each once")
    check(strongPrefix !in got && got.size == 2, "breach check: a failed fetch is left out quietly")

    asked.clear()
    val h = Health(fetch = fetch, now = { now })
    check(h.report(entries).breached == 0u && asked.isEmpty(), "breach check: nothing is sent until it runs")
    check(h.check(entries) && h.report(entries).logins.first { it.id == weak.id }.breaches == 1234uL,
        "breach check: Summer2024! seen 1234 times, matched here by its suffix")
    asked.clear(); failing = emptySet()
    check(h.check(entries + login("new.example", "me", "x7#Kp9!vQ2\$m", at = now)) && asked.size == 2,
        "breach check: a change asks only for what is new, and again for what failed")
    check(!h.check(entries) , "breach check: nothing more to ask for")
    h.clear()
    check(h.held == 0 && h.report(entries).breached == 0u, "breach check: at lock the replies are gone")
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

    // Files in the list.
    fun file(id: String, label: String, name: String, size: ULong, created: ULong, updated: ULong, mime: String = "") =
        Entry(id, "", "", "", "", false, created, updated, false, FileRef(label, name, mime, size, "0".repeat(64), "k"))
    val pass = file("f1", "Passport", "scan-2031.PDF", 1_234_567u, 25u, 55u)
    val tax = file("f2", "amazon invoice", "tax.txt", 512u, 5u, 70u)
    val m = e + pass + tax
    check(visibleEntries(m, "", Sort.NAME).map { it.id } == listOf("2", "f2", "4", "1", "3", "f1"),
        "Name sort with files: a file sorts by its label among the sites")
    check(visibleEntries(m, "", Sort.NEWEST).map { it.id } == listOf("4", "1", "f1", "2", "3", "f2") &&
        visibleEntries(m, "", Sort.RECENT).first().id == "f2", "Newest and Recently changed sort files with logins")
    check(visibleEntries(m, "", Sort.NAME, Kind.FILES).map { it.id } == listOf("f2", "f1") &&
        visibleEntries(m, "", Sort.NAME, Kind.PASSWORDS).map { it.id } == listOf("2", "4", "1", "3") &&
        visibleEntries(m, "", Sort.NAME, Kind.ALL).size == 6, "filter: Passwords, Files, All")
    run {
        val code = parseOtpauth("otpauth://totp/Shop:bob?secret=JBSWY3DPEHPK3PXP&issuer=Shop")
        val withCode = Entry("c1", "shop.example", "bob", "pw", "", true, 1u, 1u, false, totp = code)
        val codeOnly = Entry("c2", "auth.example", "", "", "", true, 1u, 1u, false, totp = code)
        val n = m + withCode + codeOnly
        check(visibleEntries(n, "", Sort.NAME, Kind.CODES).map { it.id } == listOf("c2", "c1") &&
            "c1" in visibleEntries(n, "", Sort.NAME, Kind.PASSWORDS).map { it.id } &&
            "c2" !in visibleEntries(n, "", Sort.NAME, Kind.PASSWORDS).map { it.id } &&
            hasFiles(listOf(codeOnly)),
            "filter 2FA: every entry with a code; a code alone is not under Passwords; a code alone offers the filter")
    }
    check(visibleEntries(m, "scan", Sort.NAME).map { it.id } == listOf("f1") && visibleEntries(m, "PASS", Sort.NAME).map { it.id } == listOf("f1") &&
        visibleEntries(m, "a.com", Sort.NAME).map { it.id } == listOf("2") && visibleEntries(m, "tax", Sort.NAME, Kind.PASSWORDS).isEmpty(),
        "search matches a file's label or file name, a login's site or username")
    check(hasFiles(m) && !hasFiles(e), "the filter is offered only when the vault holds a file")
    val inDecoy = setOf("2", "1", "f1")
    check(visibleEntries(m, "", Sort.NAME, Kind.ALL, inDecoy).map { it.id } == listOf("2", "1", "f1") &&
        visibleEntries(m, "b.com", Sort.NAME, Kind.PASSWORDS, inDecoy).map { it.id } == listOf("1") &&
        visibleEntries(m, "", Sort.NEWEST, Kind.ALL, emptySet()).isEmpty() && visibleEntries(m, "", Sort.NAME, Kind.ALL, null).size == 6,
        "decoy pill: the decoy segment shows only what is in the decoy; search, sort and kind apply within it")
    check(fileLine(pass.file!!) == "PDF · 1.2 MB" && fileLine(tax.file!!) == "TXT · 512 B" &&
        fileType("README") == "FILE" && fileType(".bashrc") == "FILE" && fileSize(340_400) == "340 KB" && fileSize(999) == "999 B" && fileSize(16_777_216) == "16.8 MB",
        "row: type from the extension in capitals (FILE without one) and the size")
    check(defaultLabel("passport.pdf") == "passport" && defaultLabel("archive.tar.gz") == "archive.tar" && defaultLabel("README") == "README",
        "Add form: the label starts as the file name without its extension")
    check(previewOf(pass.file!!) == Preview.PDF && previewOf(tax.file!!) == Preview.TEXT &&
        previewOf(file("f3", "x", "photo.JPG", 1u, 1u, 1u).file!!) == Preview.IMAGE &&
        previewOf(file("f4", "x", "book.docx", 1u, 1u, 1u).file!!) == Preview.NONE &&
        previewOf(file("f5", "x", "picture", 1u, 1u, 1u, "image/png").file!!) == Preview.IMAGE,
        "Open: images, text and PDF have a preview; anything else has none")
}

fun runAll() {
    val net = LocalNet()
    val hub = TestHub()
    net.fixed += HubCandidate("Decoy", decoyHub())
    net.fixed += HubCandidate(hub.name, hub.address)
    val a = Device("Pixel A", net)
    val b = Device("Pixel B", net)

    // ---- a phone with no vault ----
    val decoysA = a.store.slotCount
    val decoysB = b.store.slotCount
    check(decoysA in 5..11 && decoysB in 5..11, "new phone: the slots start with 5 to 11 decoys ($decoysA, $decoysB)")
    check(!a.vaults.hasMain() && a.store.quick == null, "new phone: no main vault, so nothing for Get and Add")
    check(a.scan(hub.offer(SessionPurpose.UNLOCK, null)).next() == Outcome.Failed("no vault") && hub.opened.isEmpty(),
        "new phone: an unlock code for a vault it does not have is refused before connecting")
    a.biometrics()
    check(a.quick.lookup("bank.com").isEmpty() && throws<ProtocolException> { a.quick.saveLocked("bank.com", "u", "p") } && a.store.inboxCount == 0,
        "new phone: Get finds nothing and a locked save is refused without a main vault")

    // ---- setup (Mac hosts; phones are guests) ----
    val (resA, resB) = setupVault(hub, a, b, "main")
    check(resA == Outcome.SetupDone(2) && resB == Outcome.SetupDone(3), "setup: phones become devices 2 and 3 ($resA, $resB)")
    check(a.stages.firstOrNull() == Stage.WAITING_FOR_OTHER_PHONE && b.stages.first() == Stage.CREATING_VAULT,
        "setup: first phone is told to wait for the other phone, second goes straight to creating")
    check(a.joins.first() == JoinProgress(mapOf(1 to "Other device", 2 to "Pixel A")) &&
        a.joins.last() == JoinProgress(mapOf(1 to "Other device", 2 to "Pixel A", 3 to "Other device"), complete = true) &&
        b.joins.last() == JoinProgress(mapOf(1 to "Other device", 2 to "Other device", 3 to "Pixel B"), complete = true),
        "setup: the join picture fills in, with fallback names from a Mac that sends none (${a.joins.size} / ${b.joins.size})")
    check(JoinProgress.parse(mapOf("1" to " Mac ", "4" to "x", "2" to "", "3" to 5)) == mapOf(1 to "Mac") &&
        !JoinProgress(mapOf(1 to "a", 2 to "b", 3 to "c"), newcomer = 3).edge(1, 3) &&
        JoinProgress(mapOf(1 to "a", 2 to "b", 3 to "c"), newcomer = 3).edge(1, 2) && !JoinProgress(mapOf(1 to "a")).edge(1, 2),
        "join picture: received names cleaned; the new device's lines only when complete")
    val mainA = a.stored("Main ")
    val mainB = b.stored("main")
    check(mainA != null && mainB != null && mainA.deviceId == 2 &&
        KeyShare.fromBytes(mainA.share).vaultPublicKey().contentEquals(hub.share.vaultPublicKey()) &&
        mainA.roster.getValue(3).contentEquals(b.identity.publicKey()) &&
        mainB.vault.contentEquals(hub.vault.toBytes()), "setup: share, roster and vault are in the slot for the QR's name")
    check(a.store.slotCount == decoysA + 2 && b.store.slotCount == decoysB + 2, "setup: two more slots among the fillers (the vault and its decoy vault)")
    val heldA = a.decoyStored()
    val heldB = b.decoyStored()
    check(heldA != null && heldB != null && heldA.vault.contentEquals(hub.decoyVault.toBytes()) && heldB.vault.contentEquals(hub.decoyVault.toBytes()) &&
        !heldA.vault.contentEquals(hub.vault.toBytes()) && heldA.share.contentEquals(mainA!!.share) && heldA.deviceId == 2 && heldB.deviceId == 3 &&
        heldA.roster.getValue(3).contentEquals(b.identity.publicKey()) && VaultLog.fromBytes(heldA.log).count() == 0uL,
        "setup: the decoy vault the Mac sent is in the decoy slot, with the same share and roster and an empty log")
    check(a.vaults.isMain(hub.vault.toBytes()) && b.vaults.isMain(hub.vault.toBytes()), "setup: the first vault on a phone becomes its main vault")
    check(a.stored("mian") == null && a.stored("main2") == null, "a wrong name has no slot of its own")
    check(a.scan(hub.offer(SessionPurpose.PAIR, null)).next() == Outcome.Failed("already set up") && hub.opened.isEmpty(),
        "setup: a pair code for a name this phone already has is refused before connecting")
    check(a.scan(hub.offer(SessionPurpose.PAIR, null, "second")).next() == Outcome.Failed("already set up") && hub.opened.isEmpty() &&
        a.store.slotCount == decoysA + 2, "setup: one vault per phone; a pair code for any other name is refused too")

    // Mac has one login before any unlock.
    val bank = login("bank.com", "alice", "hunter2", at = nowSeconds() - 100)
    synchronized(hub.logLock) { hub.log.add(hub.unlocked.sealEntry(hub.vault, bank)) }

    // ---- phone B as guest of the v3 Mac ----
    val unlockQr = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val approvalsBefore = b.approvals
    val outU = b.scan(unlockQr)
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
    check(resU is Outcome.Unlocked && b.unlockingWith == hub.name, "guest: phone is unlocked too, showing \"Unlocking with ${b.unlockingWith}\" ($resU)")
    check(b.approvals - approvalsBefore == 1, "guest: one approval, right after the scan, and no second question")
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
    check(b.stored("main")?.names?.get(1) == hub.name, "the Mac's device name is remembered in the vault's blob")

    // ---- wrong challenge from the Mac ----
    b.unlockingWith = null
    val qrBad = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outBad = b.scan(qrBad)
    val pBad = hub.opened.next()
    pBad.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(hub.identity.publicKey()), "name" to hub.name))
    val err = hub.expect(pBad, "error")
    check(outBad.next() is Outcome.Failed && b.unlockingWith == null && b.finding == hub.name,
        "guest: a challenge that is not this vault's is refused, no partial sent (${err["reason"]})")
    pBad.conn.close()

    // ---- the Mac denies after the guest's partial ----
    val qrDeny = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outD = b.scan(qrDeny)
    val pD = hub.opened.next()
    pD.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    hub.expect(pD, "partial")
    pD.send(mapOf("t" to "denied"))
    check(outD.next() == Outcome.Denied, "guest: a host that answers denied ends the unlock as Denied")
    pD.conn.close()

    // ---- unknown device QR, and codes that are not Vulti's ----
    val stranger = SessionInitiator(SessionPurpose.UNLOCK, SoftwareIdentity())
    check(b.scan(qrWithVault(stranger.qr(), "main")).next() == Outcome.Failed("unknown device"), "guest: QR from a device outside the roster is refused")
    check(throws<ProtocolException> { readScan("https://example.com") }, "scan: a code that is not Vulti's is refused before any approval")
    val named = readScan(qrWithVault(stranger.qr(), "  Family  Vault "))
    check(named.vaultName == "family vault" && named.purpose == SessionPurpose.UNLOCK && named.qr == stranger.qr(),
        "scan: the QR gives the offer, its purpose and the normalised vault name")

    // ---- quick tier while locked (phone A) ----
    a.biometrics()
    a.quick.saveLocked("https://shop.example/login", "bob", "sh0p")
    a.biometrics()
    val usesBefore = a.key.uses
    check(a.quick.lookup("www.shop.example").map { it.password } == listOf("sh0p"), "locked Add: Get finds it on this phone straight away")
    check(a.key.uses - usesBefore == 1, "Get costs exactly one key operation")
    check(throws<NotApprovedException> { a.quick.lookup("shop.example") }, "Get needs a fresh approval every time")
    // Locked Edit: a new password for the same login keeps its one-time code.
    val code = parseOtpauth("otpauth://totp/Shop:bob?secret=JBSWY3DPEHPK3PXP&issuer=Shop")
    a.biometrics()
    a.quick.saveLocked("shop.example", "bob", "sh0p2", code)
    a.biometrics()
    val edited = a.quick.find("shop")
    check(edited.size == 1 && edited[0].password == "sh0p2" && edited[0].totp == code,
        "locked Edit: Get shows the new password at once and keeps the code")
    a.biometrics()
    check(a.quick.lookup("nothing.example").isEmpty(), "Get for an unknown site: None found")
    a.biometrics()
    // A locked Edit of the Mac's entry: new username, password and notes; becomes a pending save.
    a.quick.saveLocked("bank.com", "alice.b", "locked-pw", notes = "pin 4321", editOf = "alice")
    a.biometrics()
    val bankNow = a.quick.find("bank.com")
    check(bankNow.size == 1 && bankNow[0].username == "alice.b" && bankNow[0].notes == "pin 4321",
        "locked Edit: Get shows the new username and notes at once, in place of the old login")
    check(a.store.inboxCount == 3 && VaultLog.fromBytes(a.stored("main")!!.log).count() == 0uL,
        "all three locked saves are in the inbox; the vault's blob is untouched while locked")

    // ---- passkeys while locked (phone A) ----
    a.quick.locked() // the stored() check above left an approval unused
    check(a.vaults.passkeys().isEmpty(), "no passkeys listed with the system yet")
    check(throws<NotApprovedException> { a.quick.createPasskey("login.shop.example", "bob", byteArrayOf(1, 2, 3), emptyList()) },
        "saving a passkey needs an approval")
    a.biometrics()
    val pkUses = a.key.uses
    val pk = a.quick.createPasskey("Login.Shop.example", "bob", byteArrayOf(1, 2, 3), emptyList())
    check(a.key.uses - pkUses == 1 && pk.rpId == "login.shop.example" && pk.privateKey.size == 32,
        "a new passkey: one approval, one key operation, its rpId lowercased")
    val listed = a.vaults.passkeys()
    check(listed.size == 1 && listed[0].credentialId.contentEquals(pk.credentialId) && listed[0].userName == "bob" &&
        listed[0].userHandle.contentEquals(byteArrayOf(1, 2, 3)) && a.store.passkeys!!.toString(Charsets.UTF_8).let { s ->
            !s.contains(B64.encode(pk.privateKey)) && !s.contains(hex(pk.privateKey)) },
        "it is listed with the system at once, without its key")
    check(a.store.inboxCount == 4, "the passkey waits in the inbox like any locked save")

    // ---- unsynced changes (phone A): the count, the sealed notes, the list ----
    check(a.vaults.unsyncedCount() == 4 && unsyncedLabel(4) == "4 unsynced changes" && unsyncedLabel(1) == "1 unsynced change",
        "unsynced: every locked save counts, with no approval (${unsyncedLabel(a.vaults.unsyncedCount())})")
    val noteBytes = a.store.inboxNotes().values.toList()
    check(noteBytes.size == 4 && noteBytes.map { it.size }.toSet().size == 1 &&
        listOf("shop.example", "bank.com", "bob", "alice", "sh0p", "passkey", "edit").none { plain ->
            noteBytes.any { String(it, Charsets.ISO_8859_1).contains(plain) } },
        "unsynced: each save has a note of one length that shows no site, username or password")
    check(throws<NotApprovedException> { a.quick.unsynced() }, "unsynced: the list needs an approval")
    a.biometrics()
    val listUses = a.key.uses
    val unsynced = a.quick.unsynced()
    val unsyncedRows = unsynced.changes.map { "${it.site} ${it.username} ${it.what}" }
    check(a.key.uses - listUses == 4 && unsynced.more == 0 && unsynced.changes.none { it.shared } &&
        unsyncedRows == listOf("login.shop.example bob Passkey added", "bank.com alice.b Edited", "shop.example bob Added", "shop.example bob Added"),
        "unsynced: one approval opens each note: newest first, the site, the username and what it was ($unsyncedRows)")
    check(unsynced.changes.all { kotlin.math.abs(it.atMs - System.currentTimeMillis()) < 60_000 }, "unsynced: and when")
    // A save from a version without notes, and one for another vault.
    a.vaults.addToInbox(a.vaults.mainVault()!!, Vault.fromBytes(a.vaults.mainVault()!!).sealEntry(login("old.example", "o", "old-pw")))
    a.store.addInbox(ByteArray(8) { 7 } + ByteArray(80))
    a.biometrics()
    val withOld = a.quick.unsynced()
    check(a.vaults.unsyncedCount() == 5 && withOld.changes.size == 5 && withOld.changes[0].site == null && withOld.changes[0].what == "Saved change",
        "unsynced: a save without a note counts and is listed without a site; another vault's item is not counted")
    val capped = a.vaults.unsynced(limit = 2) { null }
    check(capped.changes.size == 2 && capped.more == 3, "unsynced: past the cap the rest are only counted")
    val stranger2 = WindowKey(2_000).also { it.authenticate() }
    check(a.vaults.unsynced { openUnsyncedNote(stranger2, stranger2.publicKey, it) }.changes.all { it.site == null },
        "unsynced: another device's key opens no note")
    // Both go again: the checks after this count what the locked saves above became.
    a.store.inbox().keys.filter { it !in a.store.inboxNotes() }.forEach { a.store.removeInbox(it) }
    check(a.store.inboxCount == 4 && a.store.noteCount == 4, "unsynced: the four saves and their notes are as they were")
    a.biometrics()
    check(throws<PasskeyExistsException> { a.quick.createPasskey("login.shop.example", "bob", byteArrayOf(1, 2, 3), listOf(pk.credentialId)) } &&
        a.store.inboxCount == 4 && a.vaults.passkeys().size == 1,
        "a site that excludes a passkey this device has: refused, nothing saved")
    check(throws<NotApprovedException> { a.quick.passkeys("login.shop.example", emptyList()) }, "sign-in needs its own approval")
    a.biometrics()
    val signIn = a.quick.passkeys("login.shop.example", emptyList())
    check(signIn.size == 1 && signIn[0].privateKey.contentEquals(pk.privateKey), "sign-in finds it with one approval")
    a.biometrics()
    check(a.quick.passkeys("shop.example", emptyList()).isEmpty(), "only for exactly its rpId, not the parent domain")
    a.biometrics()
    check(a.quick.passkeys("login.shop.example", listOf(byteArrayOf(9))).isEmpty(), "not when the site allows other ids only")
    a.biometrics()
    check(a.quick.lookup("login.shop.example").map { it.password } == listOf("sh0p2"),
        "fill on the same site gets the password only, never the passkey as an empty login")
    val assertion = passkeyAssert(signIn[0], ByteArray(32))
    check(assertion.userHandle.contentEquals(byteArrayOf(1, 2, 3)) && assertion.signature.isNotEmpty(), "the found passkey signs")

    // ---- what a browser sends through Credential Manager (WebAuthn.kt) ----
    check(WebAuthn.rpMatchesOrigin("shop.example", "https://login.shop.example") &&
        WebAuthn.rpMatchesOrigin("login.shop.example", "https://login.shop.example:443") &&
        !WebAuthn.rpMatchesOrigin("login.shop.example", "https://shop.example") &&
        !WebAuthn.rpMatchesOrigin("shop.example", "https://evilshop.example") &&
        !WebAuthn.rpMatchesOrigin("shop.example", "http://shop.example") &&
        !WebAuthn.rpMatchesOrigin("co.uk", "https://bank.co.uk") &&
        !WebAuthn.rpMatchesOrigin("other.example", "https://shop.example"),
        "a site's passkey only for its own https origin or a subdomain, never a public suffix")
    val createJson = """{"rp":{"id":"Shop.Example","name":"Shop"},"user":{"id":"${WebAuthn.b64url(byteArrayOf(7, 8))}","name":"bob@shop","displayName":"Bob"},
        "challenge":"${WebAuthn.b64url(byteArrayOf(1, 2, 3, 4))}","pubKeyCredParams":[{"type":"public-key","alg":-8},{"type":"public-key","alg":-7}],
        "excludeCredentials":[{"type":"public-key","id":"${WebAuthn.b64url(pk.credentialId)}"}]}"""
    val cr = WebAuthn.parseCreate(createJson, "https://shop.example")
    check(cr.rpId == "shop.example" && cr.userHandle.contentEquals(byteArrayOf(7, 8)) && cr.userName == "bob@shop" && cr.es256 &&
        cr.challenge.contentEquals(byteArrayOf(1, 2, 3, 4)) && cr.excluded.single().contentEquals(pk.credentialId),
        "create(): rpId, user, challenge, ES256 and the excluded ids are read")
    check(!WebAuthn.parseCreate(createJson.replace("\"alg\":-7", "\"alg\":-257"), "https://shop.example").es256 &&
        WebAuthn.parseCreate(createJson.replace("\"rp\":{\"id\":\"Shop.Example\",", "\"rp\":{"), "https://www.shop.example").rpId == "www.shop.example",
        "create(): a site without ES256 is refused; no rp id means the origin's host")
    val getJson = """{"rpId":"login.shop.example","challenge":"${WebAuthn.b64url(byteArrayOf(5))}","allowCredentials":[{"type":"public-key","id":"${WebAuthn.b64url(pk.credentialId)}"}]}"""
    val gr = WebAuthn.parseGet(getJson, "https://login.shop.example")
    check(gr.rpId == "login.shop.example" && gr.allow.single().contentEquals(pk.credentialId) && WebAuthn.rpIdOf(getJson) == "login.shop.example" &&
        WebAuthn.allowOf(getJson).size == 1 && WebAuthn.rpIdOf("not json") == null, "get(): rpId, challenge and allowed ids are read")
    val (cdj, hash) = WebAuthn.clientData("webauthn.get", gr.challenge, "https://login.shop.example", null)
    val cd = Json.parseObject(cdj.toString(Charsets.UTF_8))
    check(cd["type"] == "webauthn.get" && cd["origin"] == "https://login.shop.example" && cd["challenge"] == WebAuthn.b64url(byteArrayOf(5)) &&
        hash.contentEquals(java.security.MessageDigest.getInstance("SHA-256").digest(cdj)) &&
        WebAuthn.clientData("webauthn.get", gr.challenge, "https://x.example", ByteArray(32) { 3 }).second.contentEquals(ByteArray(32) { 3 }),
        "clientDataJSON for the origin; the browser's own hash is signed when it sends one")
    val aj = Json.parseObject(WebAuthn.assertionJson(passkeyAssert(signIn[0], hash), cdj))
    val ar = aj["response"] as Map<*, *>
    check(aj["id"] == WebAuthn.b64url(pk.credentialId) && aj["type"] == "public-key" &&
        WebAuthn.unb64url(ar["userHandle"] as String).contentEquals(byteArrayOf(1, 2, 3)) &&
        WebAuthn.unb64url(ar["authenticatorData"] as String).size == 37,
        "get() answer: the credential id, user handle and authenticator data, base64url")
    val rj = Json.parseObject(WebAuthn.registrationJson(passkeyRegister(signIn[0], hash), cdj))
    val rr = rj["response"] as Map<*, *>
    check((rr["publicKeyAlgorithm"] as Number).toInt() == -7 && WebAuthn.unb64url(rr["publicKey"] as String).size == 91 &&
        (rr["attestationObject"] as String).isNotEmpty() && !(rr["publicKey"] as String).contains('='),
        "create() answer: an ES256 public key (SPKI) and the attestation object")

    // ---- engine as host (A) with engine as guest (B) ----
    val (hA, gB) = hostAndJoin(a, b) // a phone host asks for biometrics before showing the QR
    check(splitQr(a.qr!!).vaultName == "main", "phone host: the QR it shows carries the vault name")
    check(hA is Outcome.Unlocked && gB is Outcome.Unlocked, "phone host + phone guest: both unlocked ($hA / $gB)")
    a.adopt(hA); b.adopt(gB)
    check(a.link!!.peerName == "Pixel B" && b.link!!.peerName == "Pixel A", "both show Linked to the other's name")
    check(eventually { same(a.entries(), b.entries()) && a.entries().any { it.host == "late.example" } && a.entries().any { it.host == "shop.example" } },
        "both end with identical entries (A got B's, the locked shop.example save was accepted)")
    check(a.store.inboxCount == 0, "unlock moved the locked saves from the inbox into the main vault's log")
    check(a.vaults.unsyncedCount() == 0 && a.store.noteCount == 0, "unsynced: their notes went with them; the count is zero")
    check(eventually { a.vault!!.contents.pending.size == 1 }, "the locked bank.com change is a pending save on the host")
    val pending = a.vault!!.contents.pending.firstOrNull()
    check(pending?.host == "bank.com" && pending.username == "alice.b" && pending.editOf == "alice" && pending.notes == "pin 4321",
        "pending save shows site, the new username, the old one and the notes")
    check(eventually { !a.quick.isDirty } && a.quick.rebuilds >= 1, "host rebuilt its quick store under the approval it gave for Unlock")
    check(a.entries().count { it.passkey != null } == 1 && a.entries().first { it.passkey != null }.let { it.password.isEmpty() && it.host == "login.shop.example" },
        "unlock added the locked passkey as its own entry, with no password")
    check(a.vaults.passkeys().map { it.credentialId.toList() } == listOf(pk.credentialId.toList()),
        "the rebuild lists the vault's passkeys with the system")
    if (pending != null) a.vault!!.resolve(pending, SaveResolution.Update(updateTarget(pending.matches)!!))
    check(eventually { b.entries().any { it.id == bank.id && it.password == "locked-pw" && it.username == "alice.b" && it.notes == "pin 4321" && it.editOf == null } } &&
        a.vault!!.contents.pending.isEmpty(),
        "Update on the host changes username, password and notes, and reaches the guest")
    val gift = b.vault!!.add("gift.example", "carol", "g1ft", "notes")
    check(eventually { a.entries().any { it.id == gift.id && it.notes == "notes" } }, "an add on the guest appears on the host")
    a.vault!!.edit(a.vault!!.entry(gift.id)!!, "gift.example", "carol", "g1ft-2", "notes", true)
    check(eventually { b.entry(gift.id)?.password == "g1ft-2" }, "an edit on the host appears on the guest")
    // Password history travels with the login.
    check(b.entry(gift.id)?.passwordHistory?.map { it.password } == listOf("g1ft") &&
        b.entry(gift.id)!!.passwordHistory[0].replacedAt >= gift.updatedAt,
        "history: the guest has the replaced password, dated, under Password history")
    b.vault!!.edit(b.entry(gift.id)!!, "gift.example", "carol", "g1ft-2", "notes changed", true)
    check(eventually { a.entry(gift.id)?.notes == "notes changed" } && a.entry(gift.id)!!.passwordHistory.size == 1,
        "history: an edit that keeps the password adds nothing")
    b.vault!!.edit(b.entry(gift.id)!!, "gift.example", "carol", "g1ft-3", "notes", true)
    check(eventually { a.entry(gift.id)?.passwordHistory?.map { it.password } == listOf("g1ft-2", "g1ft") },
        "history: a change on the guest reaches the host with both earlier passwords, newest first")
    check(sharedLogins(SharedState(true, emptyList(), emptyList(), 0u, 0u), a.entries()).let { s ->
            s.any { it.id == gift.id } && s.all { it.passwordHistory.isEmpty() } },
        "history: what members get carries no earlier password")
    b.vault!!.delete(b.vault!!.entry(gift.id)!!)
    check(eventually { a.vault!!.entry(gift.id) == null }, "a delete on the guest disappears on the host")
    check(eventually { same(a.entries(), b.entries()) }, "lists identical after edits on both sides")
    // Each device records its last sync in the vault; the others see it, never as an entry.
    val t0 = nowSeconds()
    check(a.vault!!.noteSynced(1, "Pixel A", t0) && !a.vault!!.noteSynced(1, "Pixel A", t0 + 60),
        "a device's sync record is written, then not again within 5 minutes")
    check(eventually { b.vault!!.contents.devices.any { it.id.toInt() == 1 && it.name == "Pixel A" && it.syncedAt >= t0.toULong() } } &&
        b.entries().none { it.id.startsWith("vulti-device") } && a.entries().none { it.id.startsWith("vulti-device") },
        "the other device sees when it last synced; the record is never a login")
    check(a.entries().first { it.id == bank.id }.createdAt == bank.createdAt, "edits keep createdAt")
    // The guest's quick store follows its list (B approved just before; A's window may be over).
    b.biometrics(); b.quick.noteEntries(b.vault!!.vaultBytes, b.entries()); b.quick.rebuildIfApproved()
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
    // Changing only a login's notes also rebuilds it, so a locked Edit starts from the notes it has.
    b.biometrics()
    b.vault!!.edit(b.entries().first { it.host == "after.example" }, "after.example", "d", "e", "gate 12", true, null)
    check(eventually { b.entries().any { it.host == "after.example" && it.notes == "gate 12" } && !b.quick.isDirty },
        "a notes-only change is rebuilt into the quick store")
    b.biometrics()
    check(b.quick.lookup("after.example").map { it.notes } == listOf("gate 12"), "Get shows the changed notes, for a locked Edit to start from")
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

    // ---- host denied by a guest (the Mac's app never scans; a v3 guest written from the doc) ----
    a.qrs.clear()
    val hDq = a.host("main")
    val denyQr = splitQr(a.qrs.next()).qr
    run {
        val c = FrameConnection.connect(net.advertised.getValue("Pixel A"))
        val responder = SessionResponder(denyQr, hub.identity, listOf(hub.roster.getValue(2)))
        c.send(mapOf("t" to "hello", "sid" to hex(readOffer(denyQr).sessionId), "response" to B64.encode(responder.response())))
        val session = responder.complete(c.receive().bytes("finish"))
        val request = Json.parseObject(String(session.open(c.receive().bytes("c"))))
        check(request.type == "unlock_request" && request["name"] == "Pixel A", "phone host: sends unlock_request with its name")
        c.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(mapOf("t" to "denied")).toByteArray()))))
        val hD = hDq.next()
        check(hD == Outcome.Denied, "phone host: a guest's denied is still accepted ($hD)")
        c.close()
    }
    check(eventually { net.advertised.isEmpty() }, "host stopped advertising after a denied unlock")

    // ---- unknown device connects to a phone host ----
    a.qrs.clear()
    val hU = a.host("main")
    val hostQr = splitQr(a.qrs.next()).qr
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
    val hC = a.host("main")
    a.qrs.next()
    val wrong = FrameConnection.connect(net.advertised.getValue("Pixel A"))
    wrong.send(mapOf("t" to "hello", "sid" to "00", "response" to ""))
    check(wrong.receive().type == "error", "phone host answers error for a session id it does not own")
    wrong.close()
    a.engine.cancel()
    check(hC.next() == Outcome.Cancelled && eventually { net.advertised.isEmpty() }, "host cancel: stops listening and advertising")

    // ---- device A unlocks as guest of the Mac too ----
    val qrA = hub.offer(SessionPurpose.UNLOCK, hub.others())
    val outA2 = a.scan(qrA)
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

    filesTest(hub, a, b)
    itemsTest(hub, a, b)
    decoyTest(net, hub, a, b, bank.id)
    activityTest(a, b)
    renameTest(net)
    addDeviceTest(net)
    vaultsTest(net, a, b)
    shareTest(net)
    autoSyncTest(net)
    backupTest(net)
    emergencyTest(net)
    twoDeviceTest(net)
}

/** Files: the entry syncs with the log, the blob is asked for and sent in pieces over the link. */
fun filesTest(hub: TestHub, a: Device, b: Device) {
    // ---- with the Mac (written from the document) ----
    var link = unlockWithHub(hub, b)
    check(eventually { same(b.entries(), hub.entries()) }, "files: phone linked to the Mac")
    val deedBytes = "%PDF-1.7 the deed".toByteArray()
    val deed = link.addFile("deed", deedBytes)
    val deedBlob = deed.file!!.blob
    check(eventually { b.entry(deed.id)?.let { b.vault!!.hasFile(it) } == true } &&
        b.vault!!.readFile(b.entry(deed.id)!!)!!.contentEquals(deedBytes),
        "files: a file added on the Mac arrives on the phone and opens to the same bytes")
    check(b.entry(deed.id)!!.file == deed.file && link.wanted.toList() == listOf(deedBlob), "files: the phone asked for exactly the blob it was missing")

    val bigBytes = randomBytes(700_000)
    val passport = b.vault!!.addFile(" Passport ", "passport.pdf", "application/pdf", bigBytes, "expires 2031")
    val pf = passport.file!!
    check(passport.host == "" && passport.username == "" && passport.password == "" && !passport.quick && pf.label == "Passport" &&
        pf.size == 700_000uL && b.store.blobs.containsKey(pf.blob), "files: a file entry has no site, no quick access, and its blob is stored first")
    check(eventually { hub.blobs.containsKey(pf.blob) } && openFile(pf, hub.blobs.getValue(pf.blob)).contentEquals(bigBytes) &&
        link.piecesIn[pf.blob] == 3, "files: a 700 KB file goes to the Mac in 3 pieces of at most 262144 bytes, in order (${link.piecesIn[pf.blob]})")
    check(throws<VultiException> { b.vault!!.addFile("huge", "huge.bin", "", ByteArray(maxFileSize().toInt() + 1), "") } &&
        b.entries().none { it.file?.label == "huge" }, "files: a file over 16 MiB is refused")

    // Blobs the phone must not keep; the link stays up.
    hub.blobMode = "wronghash"
    val bad1 = link.addFile("wrong hash", randomBytes(4_000))
    check(eventually { bad1.file!!.blob in link.answered }, "files: the Mac answered with a blob that has the wrong hash")
    hub.blobMode = "gap"
    val bad2 = link.addFile("gap", randomBytes(4_000))
    check(eventually { bad2.file!!.blob in link.answered }, "files: the Mac answered with a gap in seq")
    hub.blobMode = "none"
    val bad3 = link.addFile("not held", randomBytes(4_000))
    check(eventually { bad3.file!!.blob in link.answered }, "files: the Mac answered blob_none")
    val stray = sealFile(randomBytes(4_000))
    link.sendBlob(stray.blobId, stray.blob)
    link.sendBlob(deedBlob, hub.blobs.getValue(deedBlob)) // already here: not asked for any more
    link.p.send(mapOf("t" to "blob", "id" to "../../x", "seq" to 0, "last" to true, "data" to "AAAA"))
    link.p.send(mapOf("t" to "blob_want", "ids" to listOf("../../x", stray.blobId)))
    // Messages are handled in order: once this edit is on the phone, everything above was handled.
    val marker = login("marker.example", "m", "1")
    link.save(marker)
    check(eventually { b.entry(marker.id) != null } && b.link!!.linked && eventually { link.piecesIn.isNotEmpty() && b.link!!.linked },
        "files: after a wrong hash, a gap, blob_none and blobs nobody asked for, the link is still up")
    val missing = listOf(bad1, bad2, bad3).map { it.file!!.blob }.toSet()
    check(b.vault!!.missingBlobs().toSet() == missing && missing.none { b.store.blobs.containsKey(it) } &&
        !b.store.blobs.containsKey(stray.blobId) && b.store.blobs.keys.all { isFileBlobId(it) },
        "files: none of them was kept; the three entries are shown as not on this device yet")
    check(!b.vault!!.hasFile(b.entry(bad1.id)!!) && b.vault!!.readFile(b.entry(bad1.id)!!) == null, "files: a missing file cannot be opened")
    check(link.wanted.count { it in missing } == 3 && link.wanted.toSet().size == link.wanted.size,
        "files: each id is asked for at most once per link, also after later deltas")
    b.lock()
    check(eventually { link.ended == "bye" }, "files: phone locks")

    // The next link with a device that has them brings them.
    hub.blobMode = "ok"
    link = unlockWithHub(hub, b)
    check(eventually { listOf(bad1, bad2, bad3).all { e -> b.entry(e.id)?.let { b.vault!!.hasFile(it) } == true } } && b.vault!!.missingBlobs().isEmpty() &&
        link.wanted.toSet() == missing, "files: blobs missing after one link arrive on the next link with a device that holds them")

    // Delete, on either side, removes the blob on both.
    link.save(deed.copy(deleted = true, updatedAt = deed.updatedAt + 10u))
    check(eventually { b.entry(deed.id) == null && !b.store.blobs.containsKey(deedBlob) } && !hub.blobs.containsKey(deedBlob),
        "files: a delete on the Mac removes the blob from the phone")
    b.vault!!.delete(b.entry(passport.id)!!)
    check(!b.store.blobs.containsKey(pf.blob) && eventually { !hub.blobs.containsKey(pf.blob) },
        "files: a delete on the phone removes the blob there and (the marker keeps the file) on the Mac")

    // Mac to phone: piece 0 of a 700 KB blob, then logins both ways and a wait past the lost-after time, then the rest.
    hub.blobMode = "slow"
    val slowBytes = randomBytes(700_000)
    val slow = link.addFile("slow", slowBytes)
    check(eventually { link.slowStarted }, "files: the Mac sent the first piece of a 700 KB blob and holds back the rest")
    val midPhone = b.vault!!.add("mid.example", "p", "1", "")
    val midMac = login("macmid.example", "m", "2")
    link.save(midMac)
    check(eventually { hub.entries().any { it.id == midPhone.id } && b.entry(midMac.id) != null },
        "files: logins saved on both sides in the middle of an incoming blob still sync")
    Thread.sleep(fast.deadMs + 300)
    check(b.link!!.linked && link.ended == null && !b.store.blobs.containsKey(slow.file!!.blob),
        "files: the link stays up past the lost-after time (1.2 s here) with a blob half received")
    link.resume.countDown()
    check(eventually { b.entry(slow.id)?.let { b.vault!!.hasFile(it) } == true } &&
        b.vault!!.readFile(b.entry(slow.id)!!)!!.contentEquals(slowBytes) && b.link!!.linked,
        "files: the rest of the pieces arrive after the other messages and the blob is intact")
    hub.blobMode = "ok"

    // Phone to Mac: an 8 MB blob; the phone must answer the Mac's `changed` between its pieces.
    val outBytes = randomBytes(8_000_000)
    link.changedOnFirstPiece = true
    val out = b.vault!!.addFile("big", "big.bin", "", outBytes, "")
    val outPieces = (8_000_000 + 40 + 262_143) / 262_144
    check(eventually(30_000) { hub.blobs.containsKey(out.file!!.blob) } && openFile(out.file!!, hub.blobs.getValue(out.file!!.blob)).contentEquals(outBytes) &&
        link.piecesIn[out.file!!.blob] == outPieces, "files: an 8 MB file goes to the Mac intact in $outPieces pieces (${link.piecesIn[out.file!!.blob]})")
    check(link.summaryDuringBlob == true, "files: the sending phone answered `changed` with a summary before its last piece (${link.summaryDuringBlob})")
    check(!link.mixed && b.link!!.linked && link.ended == null, "files: pieces of two blobs were never mixed; the link is up")
    b.vault!!.delete(b.entry(out.id)!!)
    check(eventually { !hub.blobs.containsKey(out.file!!.blob) }, "files: and its delete reaches the Mac")

    // The Mac leaves; the phone stays unlocked and adds a file while not linked.
    link.bye()
    check(eventually { b.link?.linked == false } && b.vault != null, "files: the Mac sent bye; the phone stays unlocked, not linked")
    val offlineBytes = "written while not linked".toByteArray()
    val offline = b.vault!!.addFile("offline", "offline.txt", "text/plain", offlineBytes, "")
    val offlineBlob = offline.file!!.blob
    check(b.vault!!.hasFile(offline) && !a.store.blobs.containsKey(offlineBlob) && !hub.blobs.containsKey(offlineBlob),
        "files: a file added while not linked is only on that phone")
    b.lock()

    // ---- phone with phone ----
    val (hA, gB) = hostAndJoin(a, b)
    check(a.adopt(hA) && b.adopt(gB), "files: two phones linked ($hA / $gB)")
    val expectBlobs = missing + slow.file!!.blob + offlineBlob
    check(eventually { same(a.entries(), b.entries()) && a.vault!!.contents.blobs.toSet() == expectBlobs && a.vault!!.missingBlobs().isEmpty() } &&
        a.vault!!.readFile(a.entry(offline.id)!!)!!.contentEquals(offlineBytes),
        "files: a device that was not there gets the blobs (also the one added while not linked) from the device that holds them")
    val big = (1..3).map { randomBytes(700_000 + it) }
    val bigEntries = big.mapIndexed { i, bytes -> a.vault!!.addFile("scan $i", "scan$i.png", "image/png", bytes, "") }
    val during1 = b.vault!!.add("during.example", "b", "1", "")
    val during2 = a.vault!!.add("meanwhile.example", "a", "2", "")
    check(eventually { a.entry(during1.id) != null && b.entry(during2.id) != null }, "files: logins saved on both sides while blobs transfer still sync")
    check(eventually { bigEntries.all { e -> b.entry(e.id)?.let { b.vault!!.hasFile(it) } == true } } &&
        bigEntries.indices.all { b.vault!!.readFile(b.entry(bigEntries[it].id)!!)!!.contentEquals(big[it]) },
        "files: three blobs larger than one piece arrive intact")
    check(a.link!!.linked && b.link!!.linked, "files: the link did not time out while blobs went over it (lost-after 1.2 s)")
    val renamed = b.vault!!.editFile(b.entry(bigEntries[0].id)!!, "Front door", "spare key under the mat")
    check(eventually { a.entry(renamed.id)?.file?.label == "Front door" && a.entry(renamed.id)?.notes == "spare key under the mat" } &&
        a.entry(renamed.id)!!.file!!.copy(label = "scan 0") == bigEntries[0].file && a.vault!!.hasFile(a.entry(renamed.id)!!) &&
        a.entry(renamed.id)!!.createdAt == bigEntries[0].createdAt,
        "files: Edit changes the label and notes only; the blob stays")
    val goneBlob = bigEntries[1].file!!.blob
    a.vault!!.delete(a.entry(bigEntries[1].id)!!)
    check(!a.store.blobs.containsKey(goneBlob) && eventually { b.entry(bigEntries[1].id) == null && !b.store.blobs.containsKey(goneBlob) },
        "files: a delete on one phone removes the blob on both")
    check(a.store.blobs.keys == b.store.blobs.keys && a.store.blobs.keys == a.vault!!.contents.blobs.toSet(),
        "files: both phones hold exactly the blobs of the live files (${a.store.blobs.size})")
    a.biometrics(); a.quick.noteEntries(a.vault!!.vaultBytes, a.entries()); a.quick.rebuildIfApproved()
    a.biometrics()
    val door = a.quick.find("Front  Door")
    check(door.size == 1 && door[0].file == "scan0.png" && door[0].site == "Front door" &&
        door[0].username.isEmpty() && door[0].password.isEmpty(), "files: Get finds a file by its label, as its name only")
    a.biometrics()
    check(a.quick.find("scan").isEmpty(), "files: a file's label must be typed whole")
    check(a.quick.lookup("front door").isEmpty(), "files: autofill's exact lookup never sees a file")
    a.lock(); b.lock()
}

/**
 * Cards, IDs, Wi-Fi networks, secure notes and SSH keys (APP-PROTOCOL.md
 * "Items"): each kind is saved, syncs with the test Mac and between the two
 * phones, is edited, reads back from storage at the next unlock, can be in
 * the decoy, and never reaches the quick tier or a member. Older entries
 * read unchanged.
 */
fun itemsTest(hub: TestHub, a: Device, b: Device) {
    // ---- with the Mac (written from the document): an item is an entry like any other ----
    unlockWithHub(hub, b)
    check(eventually { same(b.entries(), hub.entries()) }, "items: phone linked to the Mac")
    val loginsBefore = b.entries()
    check(loginsBefore.isNotEmpty() && loginsBefore.all { it.item == null },
        "items: entries saved before items existed (and by the Mac, which has no items) read with no item (${loginsBefore.size})")
    val v = b.vault!!
    val card = v.addItem("card", " Visa ", mapOf("cardholder" to "A Smith", "number" to "4111 1111 1111 1111",
        "expiry" to "08/29", "cvv" to "123", "pin" to ""), "travel card")
    val passport = v.addItem("identity", "", mapOf("document" to "Passport", "name" to "Alice Smith", "number" to "PA1234567",
        "issuer" to "New Zealand", "issued" to "2021-03-01", "expires" to "2031-03-01"), "")
    val wifi = v.addItem("wifi", "", mapOf("ssid" to "Home;5G", "password" to "correct horse", "security" to "WPA"), "")
    val note = v.addItem("note", "Safe", emptyMap(), "12-34-56\nturn left first")
    val ssh = v.addItem("ssh", "github", mapOf(
        "private_key" to "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXk\n-----END OPENSSH PRIVATE KEY-----\n",
        "public_key" to "ssh-ed25519 AAAAC3NzaC1 alice@pixel", "passphrase" to "hunter2"), "")
    val made = listOf(card, passport, wifi, note, ssh)
    check(made.all { it.host.isEmpty() && it.username.isEmpty() && it.password.isEmpty() && !it.quick && it.file == null } &&
        card.item!!.title == "Visa" && "pin" !in card.item!!.fields,
        "items: an item entry has no site, username or password, is not quick, its title is trimmed and empty fields are left out")
    check(Items.kinds.map { it.kind } == listOf("card", "identity", "wifi", "note", "ssh") &&
        Items.kind("card")!!.fields.filter { it.secret }.map { it.key } == listOf("number", "cvv", "pin") &&
        Items.kind("ssh")!!.fields.filter { it.secret }.map { it.key } == listOf("private_key", "passphrase") &&
        Items.kind("wifi")!!.fields.filter { it.secret }.map { it.key } == listOf("password"),
        "items: five kinds; card number, CVV, PIN, Wi-Fi password, private key and passphrase are secret")
    check(eventually { made.all { e -> hub.entries().any { it.id == e.id && it.item == e.item && it.notes == e.notes && it.createdAt == e.createdAt } } },
        "items: all five kinds reach the test Mac unchanged")
    b.lock()

    // ---- phone with phone: the other phone gets them from this one ----
    val (h1, g1) = hostAndJoin(a, b)
    check(a.adopt(h1) && b.adopt(g1), "items: two phones linked ($h1 / $g1)")
    for (e in made) {
        check(eventually { a.entry(e.id)?.item == e.item && a.entry(e.id)?.notes == e.notes },
            "items: the ${Items.subtitle(e.item!!)} arrives on the other phone unchanged")
    }
    val all = a.entries()
    check(titleOf(card) == "Visa" && titleOf(passport) == "Passport" && titleOf(wifi) == "Home;5G" && titleOf(note) == "Safe",
        "items: an item is called by its title, else its first field (an ID's kind, a network's name)")
    val byKind = mapOf(Kind.CARDS to card.id, Kind.IDS to passport.id, Kind.WIFI to wifi.id, Kind.NOTES to note.id, Kind.SSH to ssh.id)
    check(byKind.all { (k, id) -> visibleEntries(all, "", Sort.NAME, k).map { it.id } == listOf(id) },
        "items: each item filter shows exactly its kind")
    check(visibleEntries(all, "", Sort.NAME, Kind.PASSWORDS).none { it.item != null } && visibleEntries(all, "", Sort.NAME, Kind.FILES).none { it.item != null },
        "items: Passwords and Files show no items")
    check(hasFiles(made) && Kind.SSH in shownKinds(all, Kind.ALL) && Kind.CARDS !in shownKinds(loginsBefore, Kind.ALL) &&
        Kind.CARDS in shownKinds(loginsBefore, Kind.CARDS),
        "items: the filter offers an item kind once the vault holds one")
    check(visibleEntries(all, "new zealand", Sort.NAME).map { it.id } == listOf(passport.id) &&
        visibleEntries(all, "wi-fi", Sort.NAME).map { it.id } == listOf(wifi.id) &&
        visibleEntries(all, "turn left", Sort.NAME).map { it.id } == listOf(note.id),
        "items: search finds an item by a field, its kind or its notes")
    check(visibleEntries(all, "4111", Sort.NAME).isEmpty() && visibleEntries(all, "hunter2", Sort.NAME).isEmpty() &&
        visibleEntries(all, "correct horse", Sort.NAME).isEmpty(), "items: search never looks in a secret")
    val names = visibleEntries(made, "", Sort.NAME).map(::titleOf)
    check(names == listOf("github", "Home;5G", "Passport", "Safe", "Visa"), "items: items sort by their title ($names)")
    check(wifiQr(wifi.item!!) == "WIFI:T:WPA;S:Home\\;5G;P:correct horse;;" && wifiQr(card.item!!) == null,
        "items: Show QR gives the standard Wi-Fi join code, escaped")

    // ---- edit on one phone, seen on the other; unknown fields kept ----
    val withUnknown = card.copy(item = card.item!!.copy(fields = card.item!!.fields + ("billing_zip" to "1010")))
    val keep = Items.edited(withUnknown, "Visa", mapOf("cvv" to "999"), "x", 1u)
    check(keep.item!!.fields["billing_zip"] == "1010" && keep.item!!.fields["cardholder"] == null && keep.item!!.fields["cvv"] == "999",
        "items: an edit replaces the kind's fields and keeps unknown ones")
    val edited = a.vault!!.editItem(a.entry(card.id)!!, "Visa Gold", a.entry(card.id)!!.item!!.fields + ("cvv" to "999"), "travel card")
    check(eventually { b.entry(card.id)?.item?.fields?.get("cvv") == "999" && b.entry(card.id)?.item?.title == "Visa Gold" } &&
        b.entry(card.id)!!.createdAt == card.createdAt && b.entry(card.id)!!.updatedAt > card.updatedAt,
        "items: an edited card syncs, with the same id and date added")
    check(throws<ProtocolException> { a.vault!!.editItem(a.entries().first { it.item == null && it.file == null }, "x", emptyMap(), "") },
        "items: a login is not edited as an item")

    // ---- never in the quick tier, never shared ----
    a.biometrics()
    check(QuickStore.rebuild(a.key, made, 0u).count() == 0uL, "items: no item reaches the quick store")
    a.biometrics(); a.quick.noteEntries(a.vault!!.vaultBytes, a.entries()); a.quick.rebuildIfApproved()
    a.biometrics()
    val visa = a.quick.find("visa gold")
    a.biometrics()
    check(visa.isEmpty() && a.quick.find("safe").isEmpty(), "items: Get finds no item, not even by its title")
    check(sharedLogins(SharedState(true, made.map { it.id }, emptyList(), 0u, 0u), a.entries()).none { it.item != null } &&
        throws<ProtocolException> { a.vault!!.setShared(a.entry(wifi.id)!!, true) },
        "items: items are never shared, even with Share all logins, and cannot be marked shared")

    // ---- in the decoy, like a login ----
    check(a.vault!!.setInDecoy(a.entry(wifi.id)!!, true) && eventually { b.vault!!.decoyIds().contains(wifi.id) },
        "items: putting the Wi-Fi network in the decoy syncs")
    check(eventually { decoyShows(hub, a)?.any { it.id == wifi.id && it.item == wifi.item && !it.quick } == true },
        "items: the decoy vault holds a copy of the item")
    a.lock(); b.lock()

    // ---- read back from storage at the next unlock, the other way round ----
    val (h2, g2) = hostAndJoin(b, a)
    check(b.adopt(h2) && a.adopt(g2), "items: the phones link again ($h2 / $g2)")
    check(eventually { a.vault!!.ready && b.vault!!.ready } &&
        listOf(edited, passport, wifi, note, ssh).all { e -> b.entry(e.id)?.item == e.item && a.entry(e.id)?.item == e.item },
        "items: every kind reads back from storage unchanged on both phones")
    check(loginsBefore.all { l -> a.entry(l.id)?.let { it.item == null && it.password == l.password } == true },
        "items: the logins are unchanged by all this")

    // ---- delete: gone everywhere, and out of the decoy ----
    check(b.vault!!.setInDecoy(b.entry(wifi.id)!!, false), "items: the Wi-Fi network leaves the decoy")
    for (e in made) b.vault!!.delete(b.entry(e.id)!!)
    check(eventually { a.entries().none { it.item != null } } && b.entries().none { it.item != null },
        "items: a delete on one phone removes the item on the other")
    check(eventually { decoyShows(hub, b)?.none { it.id == wifi.id } == true }, "items: and from the decoy vault")
    a.lock(); b.lock()
}

/**
 * The decoy vault (APP-PROTOCOL.md "The decoy vault"). [a] and [b] hold the
 * vault "main" of [hub] and, since setup, its decoy vault.
 */
fun decoyTest(net: LocalNet, hub: TestHub, a: Device, b: Device, bankId: String) {
    val decoyBytes = hub.decoyVault.toBytes()
    val slotsA = a.store.slotCount
    val slotsB = b.store.slotCount

    // ---- any other name opens the decoy vault, on host and guest ----
    b.biometrics()
    b.quick.saveLocked("held.example", "h", "h3ld") // a locked save for the main vault, waiting in the inbox
    val quickA = a.store.quick
    val writesA = a.store.quickWrites
    val writesB = b.store.quickWrites
    val rebuildsA = a.quick.rebuilds
    val mainLogA = a.stored("main")!!.log
    val approvalsA = a.approvals
    val (hD, gD) = hostAndJoin(a, b, " Holiday")
    check(a.adopt(hD) && b.adopt(gD), "decoy: a name that is not the vault's unlocks all the same, on host and guest ($hD / $gD)")
    check(a.approvals - approvalsA == 1 && splitQr(a.qr!!).vaultName == "holiday" && a.vault!!.slot.name == "holiday" && b.vault!!.slot.name == "holiday",
        "decoy: one approval, and the QR and the unlocked vault carry the name as typed")
    check(a.vault!!.isDecoy && b.vault!!.isDecoy && a.vault!!.vaultBytes.contentEquals(decoyBytes) && b.vault!!.vaultBytes.contentEquals(decoyBytes),
        "decoy: what both opened is the decoy vault")
    check(a.link!!.peerName == "Pixel B" && b.link!!.peerName == "Pixel A" && b.unlockingWith == "Pixel A", "decoy: linked and named like any unlock")
    check(eventually { a.vault!!.ready && b.vault!!.ready } && a.entries().isEmpty() && b.entries().isEmpty() &&
        a.vault!!.contents.pending.isEmpty(), "decoy: it starts empty")
    check(a.vault!!.contents.devices.any { it.id.toInt() == 1 && it.name == "Pixel A" },
        "decoy: Settings shows the same devices and sync times as the real vault")
    check(eventually { a.vault!!.contents.decoy != null && b.vault!!.contents.decoy != null } &&
        a.vault!!.contents.decoy!!.let { it.vault.isEmpty() && it.ids.isEmpty() } && b.vault!!.contents.decoy!!.vault.isEmpty(),
        "decoy: like a real vault it has a decoy state, one that names no vault and has no ids")
    val scratch = a.vault!!.add("scratch.example", "s", "1", "")
    check(eventually { b.entry(scratch.id)?.password == "1" }, "decoy: it is an ordinary vault; an entry added in it syncs over the link")
    val decoyBlobA = a.decoyStored()!!
    check(a.vault!!.setInDecoy(a.entry(scratch.id)!!, true) && a.vault!!.decoyIds() == setOf(scratch.id) &&
        eventually { b.vault!!.decoyIds() == setOf(scratch.id) } && a.entries().single().id == scratch.id,
        "decoy: Show in decoy works inside it as in a real vault: the mark is in its own state and syncs")
    check(!a.vault!!.setInDecoy(a.entry(scratch.id)!!, true) && a.vault!!.setInDecoy(a.entry(scratch.id)!!, false) && a.vault!!.decoyIds().isEmpty() &&
        a.vault!!.setInDecoy(a.entry(scratch.id)!!, true) && a.vault!!.contents.decoy!!.vault.isEmpty(),
        "decoy: and off and on again; its state still names no vault")
    check(a.vault!!.decoySlot == null && a.decoyStored()!!.vault.contentEquals(decoyBlobA.vault) && a.stored("main")!!.log.contentEquals(mainLogA),
        "decoy: none of the real vault's upkeep runs in it: no other slot, and the real vault's blob is untouched")
    a.biometrics(); a.quick.rebuildIfApproved()
    check(!a.quick.isDirty && a.quick.rebuilds == rebuildsA && a.store.quickWrites == writesA && a.store.quick === quickA && b.store.quickWrites == writesB,
        "decoy: it never touches the quick store")
    check(b.store.inboxCount == 1 && b.entries().none { it.host == "held.example" } && !a.vaults.isMain(decoyBytes),
        "decoy: it is never the main vault; the locked save stays in the inbox")
    a.biometrics()
    check(a.quick.lookup("scratch.example").isEmpty(), "decoy: Get does not see it")
    check(a.store.slotCount == slotsA && b.store.slotCount == slotsB, "decoy: unlocking it adds no slot")
    a.lock(); b.lock()

    // ---- the right name, by the same steps, opens the real vault on both ----
    val (hR, gR) = hostAndJoin(a, b)
    check(a.adopt(hR) && b.adopt(gR) && !a.vault!!.isDecoy && !b.vault!!.isDecoy && a.vault!!.vaultBytes.contentEquals(hub.vault.toBytes()),
        "decoy: the right name on the host opens the real vault on host and guest ($hR / $gR)")
    check(eventually { same(a.entries(), b.entries()) && a.entries().any { it.id == bankId } && a.entries().any { it.host == "held.example" } } &&
        b.store.inboxCount == 0, "decoy: the real unlock has the real entries and takes the locked save from the inbox")
    check(eventually { a.vault!!.contents.decoy != null && b.vault!!.contents.decoy != null } &&
        a.vault!!.contents.decoy!!.vault.contentEquals(decoyBytes) && b.vault!!.contents.decoy!!.vault.contentEquals(decoyBytes) &&
        a.vault!!.decoyIds().isEmpty(), "decoy: the real vault's state names the decoy vault the Mac made; the mark set inside the decoy changed nothing in it")
    check(a.entries().none { it.id == "vulti-decoy" } && a.entries().none { it.host == "scratch.example" },
        "decoy: its record is never among the real vault's entries, nor is anything from the decoy")
    check(eventually { decoyShows(hub, a)?.isEmpty() == true && decoyShows(hub, b)?.isEmpty() == true },
        "decoy: what was added inside the decoy is overwritten by the next real unlock, on both phones")

    // ---- the real vault decides what the decoy shows ----
    val shown = a.vault!!.add("news.example", "reader", "n3ws", "harmless")
    check(eventually { b.entry(shown.id) != null } && decoyShows(hub, a)!!.isEmpty(), "decoy: a new login is not in the decoy until it is chosen")
    val listBefore = a.entries()
    check(a.vault!!.setInDecoy(a.entry(shown.id)!!, true) && a.vault!!.decoyIds() == setOf(shown.id) && a.entries().map(::comparable) == listBefore.map(::comparable),
        "decoy: Add to decoy marks the entry; the list itself is unchanged")
    val copyA = decoyShows(hub, a)!!.singleOrNull()
    check(copyA != null && copyA.id == shown.id && copyA.host == "news.example" && copyA.username == "reader" && copyA.password == "n3ws" &&
        copyA.notes == "harmless" && !copyA.quick && copyA.file == null, "decoy: the chosen login is in this phone's decoy vault at once")
    val decoyHealth = Health(fetch = { error("no network in tests") }).report(decoyShows(hub, a)!!)
    check(decoyHealth.checked == 1u && decoyHealth.weak == 1u && decoyHealth.logins.single().id == shown.id,
        "decoy: password health works the same on what the decoy holds (n3ws is weak)")
    check(eventually { b.vault!!.decoyIds() == setOf(shown.id) && decoyShows(hub, b)?.singleOrNull()?.password == "n3ws" },
        "decoy: after sync the linked phone marks it too and has it in its own decoy slot")
    check(!a.vault!!.setInDecoy(a.entry(shown.id)!!, true) && a.vault!!.decoyIds() == setOf(shown.id), "decoy: adding it twice changes nothing")
    b.vault!!.edit(b.entry(shown.id)!!, "news.example", "reader", "n3ws-2", "harmless", true)
    check(eventually { decoyShows(hub, a)?.singleOrNull()?.password == "n3ws-2" && decoyShows(hub, b)?.singleOrNull()?.password == "n3ws-2" },
        "decoy: a password changed in the real vault (on the other phone) changes the decoy copy on both")
    check(a.entry(shown.id)?.passwordHistory?.firstOrNull()?.password == "n3ws" &&
        decoyShows(hub, a)?.singleOrNull()?.passwordHistory?.isEmpty() == true &&
        decoyShows(hub, b)?.singleOrNull()?.passwordHistory?.isEmpty() == true,
        "decoy: the real login keeps the replaced password in its history; the decoy copy has none")

    // A file is never in the decoy: not offered, and not copied even if a record lists it.
    val paper = a.vault!!.addFile("paper", "paper.txt", "text/plain", "not for the decoy".toByteArray(), "")
    check(throws<ProtocolException> { a.vault!!.setInDecoy(a.entry(paper.id)!!, true) } && a.vault!!.decoyIds() == setOf(shown.id),
        "decoy: a file cannot be added to the decoy")
    val st = a.vault!!.contents.decoy!!
    val forged = VaultLog().also {
        it.add(hub.unlocked.sealEntry(hub.vault, decoyEntry(st.copy(ids = st.ids + paper.id, updatedAt = st.updatedAt + 5u))))
    }
    a.vault!!.applyDelta(forged.deltaFor(VaultLog().summary()))
    check(a.vault!!.decoyIds() == setOf(shown.id, paper.id) && decoyShows(hub, a)!!.map { it.id } == listOf(shown.id),
        "decoy: a file listed in the decoy state by another device is still never mirrored")
    a.vault!!.add("carrier.example", "c", "1", "") // the next change on this phone takes that record to the other one
    check(eventually { b.vault!!.decoyIds() == setOf(shown.id, paper.id) && decoyShows(hub, b)?.map { it.id } == listOf(shown.id) },
        "decoy: nor on the linked phone")

    val second = b.vault!!.add("weather.example", "w", "sunny", "")
    check(eventually { a.entry(second.id) != null } && b.vault!!.setInDecoy(b.entry(second.id)!!, true) &&
        eventually { decoyShows(hub, a)?.map { it.host }?.toSet() == setOf("news.example", "weather.example") },
        "decoy: the other phone can add to the decoy as well")
    b.vault!!.delete(b.entry(second.id)!!)
    check(eventually { decoyShows(hub, a)?.map { it.id } == listOf(shown.id) && decoyShows(hub, b)?.map { it.id } == listOf(shown.id) } &&
        eventually { second.id !in a.vault!!.decoyIds() }, "decoy: a login deleted from the real vault leaves the decoy")
    check(a.vault!!.setInDecoy(a.entry(shown.id)!!, false) && shown.id !in a.vault!!.decoyIds() && decoyShows(hub, a)!!.isEmpty() &&
        eventually { shown.id !in b.vault!!.decoyIds() && decoyShows(hub, b)?.isEmpty() == true } && a.entry(shown.id) != null,
        "decoy: Remove from decoy takes it out of the decoy on both phones and leaves the real login")
    a.vault!!.setInDecoy(a.entry(shown.id)!!, true)
    check(eventually { decoyShows(hub, b)?.singleOrNull()?.password == "n3ws-2" }, "decoy: and back in again")
    check(a.store.slotCount == slotsA && b.store.slotCount == slotsB, "decoy: keeping it up to date adds no slot")
    a.lock(); b.lock()

    // ---- what a wrong name shows now ----
    val (hW, gW) = hostAndJoin(b, a, "mian")
    check(b.adopt(hW) && a.adopt(gW) && a.vault!!.isDecoy && b.vault!!.isDecoy, "decoy: a wrong name with the phones the other way round ($hW / $gW)")
    check(eventually { a.vault!!.ready && b.vault!!.ready && a.entries().size == 1 && b.entries().size == 1 } &&
        a.entries().single().let { it.id == shown.id && it.password == "n3ws-2" } && same(a.entries(), b.entries()) &&
        eventually { a.vault!!.contents.decoy?.vault?.isEmpty() == true && a.vault!!.decoyIds().isEmpty() && b.vault!!.decoyIds().isEmpty() },
        "decoy: after the real unlock it shows exactly the chosen login (what was added and marked inside it is gone), and nothing of the rest")
    check(b.vault!!.setInDecoy(b.entry(shown.id)!!, true) && eventually { a.vault!!.decoyIds() == setOf(shown.id) },
        "decoy: its own marks go on working")
    a.lock(); b.lock()
    val (hK, gK) = hostAndJoin(a, b)
    check(a.adopt(hK) && b.adopt(gK) && eventually { a.vault!!.ready && a.vault!!.decoyIds() == setOf(shown.id, paper.id) && same(a.entries(), b.entries()) } &&
        eventually { decoyShows(hub, a)?.map { it.id } == listOf(shown.id) && decoyShows(hub, b)?.map { it.id } == listOf(shown.id) },
        "decoy: another real unlock leaves the decoy's entries exactly the chosen ones ($hK / $gK)")
    a.lock(); b.lock()
    val (hL, gL) = hostAndJoin(a, b, "third name")
    check(a.adopt(hL) && b.adopt(gL) && eventually { a.vault!!.ready && a.entries().singleOrNull()?.id == shown.id && a.vault!!.decoyIds() == setOf(shown.id) },
        "decoy: and the mark made inside the decoy on an entry that is still there is kept ($hL / $gL)")
    a.lock(); b.lock()

    // ---- as guest of the Mac: the name in its QR decides, too ----
    val decoyChallenge = hub.decoyVault.unlockChallenge()
    val outM = b.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), "not main"))
    val pM = hub.opened.next()
    pM.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(decoyChallenge), "name" to hub.name))
    val partM = hub.expect(pM, "partial")
    val macDecoy = hub.decoyVault.unlock(hub.share.publicShares(), listOf(hub.share.partialUnlock(decoyChallenge), partM.bytes("partial")))
    pM.send(mapOf("t" to "partial", "partial" to B64.encode(hub.share.partialUnlock(decoyChallenge))))
    val oM = outM.next()
    check(b.adopt(oM) && b.vault!!.isDecoy && b.finding == hub.name &&
        macDecoy.reconcile(hub.decoyVault, VaultLog.fromBytes(b.decoyStored()!!.log), nowSeconds().toULong()).entries.map { it.id } == listOf(shown.id),
        "decoy: a Mac showing a code for another name unlocks the decoy vault with the phone, by the normal protocol ($oM)")
    b.lock()
    pM.conn.close()
    val outN = b.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), "not main"))
    val pN = hub.opened.next()
    pN.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(hub.vault.unlockChallenge()), "name" to hub.name))
    hub.expect(pN, "error")
    check(outN.next() is Outcome.Failed, "decoy: the real vault's challenge under another name is refused (the decoy's key does not open the real vault)")
    pN.conn.close()

    // ---- two phones that unlock before the Mac's record reached them keep the decoy the Mac made ----
    val hub2 = TestHub("Second Mac")
    net.fixed += HubCandidate(hub2.name, hub2.address)
    val c = Device("Pixel C", net)
    val d = Device("Pixel D", net)
    val (sC, sD) = setupVault(hub2, c, d, "family")
    check(sC == Outcome.SetupDone(2) && sD == Outcome.SetupDone(3), "decoy: another Mac and two more phones set up ($sC, $sD)")
    val (hC, gDd) = hostAndJoin(c, d, "family")
    check(c.adopt(hC) && d.adopt(gDd) && eventually { c.vault!!.contents.decoy != null && d.vault!!.contents.decoy != null } &&
        c.vault!!.contents.decoy!!.vault.contentEquals(hub2.decoyVault.toBytes()) && d.vault!!.contents.decoy!!.vault.contentEquals(hub2.decoyVault.toBytes()),
        "decoy: phones that unlock before the Mac's record reached them record the decoy vault they were given")
    c.lock(); d.lock()

    // ---- a vault from before the decoy vault gets one at its first real unlock ----
    val hub3 = TestHub("Old Mac").also { it.sendDecoy = false }
    net.fixed += HubCandidate(hub3.name, hub3.address)
    val e = Device("Pixel E", net)
    val f = Device("Pixel F", net)
    val fillersE = e.store.slotCount
    val (sE, sF) = setupVault(hub3, e, f, "old")
    check(sE == Outcome.SetupDone(2) && sF == Outcome.SetupDone(3) && e.store.slotCount == fillersE + 1 && e.decoyStored() == null,
        "old vault: set up by a Mac that sends no decoy: one slot, no decoy vault ($sE, $sF)")
    check(e.host("anything").next() == Outcome.Failed("no vault") && e.stored("old") != null,
        "old vault: until its first unlock another name has nothing to open")
    val (hE, gF) = hostAndJoin(e, f, "old")
    check(e.adopt(hE) && f.adopt(gF) && !e.vault!!.isDecoy, "old vault: unlocks by its name ($hE / $gF)")
    check(eventually {
        val de = e.vault!!.contents.decoy; val df = f.vault!!.contents.decoy
        de != null && df != null && de.vault.contentEquals(df.vault) &&
            e.decoyStored()?.vault?.contentEquals(de.vault) == true && f.decoyStored()?.vault?.contentEquals(de.vault) == true
    }, "old vault: its first real unlock creates the decoy; both phones end with the same one, in their decoy slots")
    check(e.store.slotCount == fillersE + 2 && hub3.unlocked.openDecoy(Vault.fromBytes(e.vault!!.contents.decoy!!.vault)).let { true },
        "old vault: the new decoy is this vault's (its key opens it) and takes one slot")
    val oldLogin = e.vault!!.add("old.example", "o", "0ld", "")
    e.vault!!.setInDecoy(e.entry(oldLogin.id)!!, true)
    check(eventually { decoyShows(hub3, f)?.singleOrNull()?.password == "0ld" }, "old vault: and it is managed like any other")
    e.lock(); f.lock()
    val (hO, gO) = hostAndJoin(f, e, "older")
    check(f.adopt(hO) && e.adopt(gO) && e.vault!!.isDecoy && eventually { e.entries().singleOrNull()?.host == "old.example" && same(e.entries(), f.entries()) },
        "old vault: now another name opens its decoy on both phones ($hO / $gO)")
    e.lock(); f.lock()

    // ---- delete removes the vault and its decoy vault ----
    val slotsE = e.store.slotCount
    e.biometrics()
    val at = e.vaults.locate("old")
    check(!at.isDecoy && at.hasVault && at.decoy?.state != null, "delete: the name finds the vault, and its decoy slot with it")
    e.vaults.delete(at.slot, emptyList(), at.decoy)
    check(e.store.slotCount == slotsE && e.stored("old") == null && e.decoyStored() == null && !e.vaults.hasMain(),
        "delete: the vault's slot and the decoy slot are gone, a filler in place of each: the slot count stays")
    check(e.host("old").next() == Outcome.Failed("no vault") && e.host("older").next() == Outcome.Failed("no vault"),
        "delete: no name opens anything on that phone now")
    check(f.stored("old") != null && f.decoyStored() != null, "delete: the other phone keeps both")

    // ---- Delete vault asked for in the decoy vault: the whole device state goes ----
    f.biometrics()
    f.quick.saveLocked("waiting.example", "w", "1")
    val strayBlob = sealFile(randomBytes(1_000))
    f.store.blobs[strayBlob.blobId] = strayBlob.blob
    f.biometrics()
    val inDecoy = f.vaults.locate("some other name")
    check(inDecoy.isDecoy && inDecoy.hasVault && f.vaults.hasMain() && f.store.quick != null && f.store.inboxCount == 1,
        "wipe: the phone has a vault, a main vault with quick store and inbox, and the decoy is what the name opened")
    f.vaults.wipe(inDecoy.slot)
    check(f.store.slotCount in 5..11 && f.stored("old") == null && f.decoyStored() == null && !f.vaults.hasMain() && f.store.main == null &&
        f.store.quick == null && f.store.inboxCount == 0 && f.store.blobs.isEmpty(),
        "wipe: Delete vault in the decoy leaves fresh fillers only: no vault, no decoy, no main vault, quick store, inbox or blobs")
    check(f.host("old").next() == Outcome.Failed("no vault") && f.host("some other name").next() == Outcome.Failed("no vault") &&
        f.scan(hub3.offer(SessionPurpose.UNLOCK, null, "old")).next() == Outcome.Failed("no vault"),
        "wipe: nothing is openable by any name, as host or guest")
    f.biometrics()
    check(f.quick.lookup("old.example").isEmpty() && f.vaults.locate("fresh").let { l -> l.isEmpty.also { l.close() } },
        "wipe: Get finds nothing, and the phone can be set up again")
}

/**
 * SPEC.md 6.19: locked events go sealed into the activity box and only an
 * unlocked vault reads them; the decoy vault shows the same kind of rows and
 * no real site, and a decoy unlock leaves the box as it was.
 */
fun activityTest(a: Device, b: Device) {
    val size = activityBoxSize().toInt()
    check(a.store.activity?.size == size && b.store.activity?.size == size,
        "activity: every phone with a main vault has an activity box, all of one size")
    // Locked on B: a Get that finds, a Get that finds nothing, a locked Add, a refused Get.
    var t = 1000.0
    var state: String? = null
    val tier = QuickTier(b.vaults, b.key, authWindowMs = 2_000, throttle = GetThrottle({ state }, { state = it }, { t }))
    fun approve() { b.approvals++; b.key.authenticate(); tier.approved() }
    approve(); val found = tier.find("bank.com")
    approve(); tier.find("nowhere-at-all.example")
    // As New login from the share sheet saves it: the shared address is the login page.
    approve(); tier.saveLocked("activity-add.example", "act", "act-pw",
        loginUrl = normalizeLoginUrl("https://jo:pw@Activity-Add.example/signin?next=/home#form", "activity-add.example"))
    for (i in 0 until 4) { approve(); tier.find("miss$i.example") }
    val refused = throws<GetThrottledException> { tier.find("one-more.example") }
    try { tier.find("and-another.example") } catch (e: GetThrottledException) {} // refused again at once: not recorded twice
    val locked = b.store.activity!!
    val text = String(locked, Charsets.ISO_8859_1)
    check(found.isNotEmpty() && refused && locked.size == size && "bank.com" !in text && "activity-add" !in text,
        "activity: locked events go into the box sealed: the same size, nothing readable")

    fun lines(d: Device) = d.vault?.contents?.activity.orEmpty().map { activityLine(it) }
    fun count(l: List<String>, s: String) = l.count { it == s }

    val (hR, gR) = hostAndJoin(a, b)
    check(a.adopt(hR) && b.adopt(gR) && !b.vault!!.isDecoy, "activity: the real vault unlocks ($hR / $gR)")
    val want = listOf("Get for bank.com", "Get found nothing", "Locked Add for activity-add.example", "Get refused (too many tries)", "Unlocked with Pixel A")
    check(eventually { lines(b).containsAll(want) }, "activity: the phone's unlock reads what happened while it was locked: ${lines(b)}")
    check(eventually { lines(a).containsAll(want) && "Unlocked with Pixel B" in lines(a) },
        "activity: the other phone shows those events too (synced), and its own unlock")
    check(eventually { listOf(a, b).all { d -> d.entries().firstOrNull { it.host == "activity-add.example" }?.loginUrl == "https://activity-add.example/signin" } },
        "login page: a locked save brings it into the vault, on both phones, without the query, fragment or credentials")
    val events = a.vault!!.contents.activity
    check(events.count { it.kind == "get_refused" } == 1, "activity: a refusal is recorded once per 10 minutes")
    check(events.filter { it.kind == "add" && it.site == "activity-add.example" }.map { it.device.toInt() } == listOf(3) && events.any { it.kind == "unlock" && it.device.toInt() == 2 },
        "activity: each event says which device it happened on")
    check(events.zipWithNext().all { (x, y) -> x.at >= y.at }, "activity: newest first")
    check(eventually { a.vault!!.contents.activity.map { it.id }.toSet() == b.vault!!.contents.activity.map { it.id }.toSet() },
        "activity: both phones show the same list")
    Thread.sleep(500)
    a.lock(); b.lock()
    val afterReal = b.store.activity!!.copyOf()

    // A wrong name: the decoy vault, which leaves the box exactly as it was.
    val (hD, gD) = hostAndJoin(a, b, "a wrong name")
    check(a.adopt(hD) && b.adopt(gD) && b.vault!!.isDecoy, "activity: a wrong name opens the decoy vault")
    check(eventually { "Unlocked with Pixel A" in lines(b) && "Get refused (too many tries)" in lines(b) },
        "activity: the decoy vault records its own unlock, and has the refusal: ${lines(b)}")
    val dl = lines(b)
    check(dl.none { "bank.com" in it || "activity-add" in it || "Locked" in it || "decoy" in it } && "Get found nothing" in dl,
        "activity: inside the decoy the list has the same kind of rows, and no real site: $dl")
    Thread.sleep(500)
    a.lock(); b.lock()
    check(b.store.activity!!.contentEquals(afterReal), "activity: a decoy unlock does not change the box")

    // A refusal made now reaches the decoy straight from the box, as the real vault's.
    t += 700
    try { approve(); tier.find("late-miss.example") } catch (e: GetThrottledException) {}
    try { tier.find("late.example") } catch (e: GetThrottledException) {}
    val (hD2, gD2) = hostAndJoin(a, b, "another wrong name")
    check(a.adopt(hD2) && b.adopt(gD2) && eventually { count(lines(b), "Get refused (too many tries)") == 2 },
        "activity: the decoy reads the new refusal from the box itself: ${lines(b)}")
    Thread.sleep(300)
    a.lock(); b.lock()
    val (hR2, gR2) = hostAndJoin(a, b)
    check(a.adopt(hR2) && b.adopt(gR2) && eventually { count(lines(b), "Get refused (too many tries)") == 2 },
        "activity: the real vault shows the same refusals")
    check(eventually { "In the decoy vault: Unlocked with Pixel A" in lines(a) },
        "activity: the owner sees that the decoy vault was opened, and with which device")
    Thread.sleep(500)
    a.lock(); b.lock()

    // The bound: the box keeps its size, the list its length.
    // Each a second apart (events alike to the second are one), and newer than anything before.
    val base = nowSeconds()
    repeat(activityBoxCells().toInt() + 30) { b.vaults.recordActivity("get_none", now = base + 1 + it) }
    check(b.store.activity!!.size == size, "activity: the box keeps its size however much happens")
    val (hR3, gR3) = hostAndJoin(a, b)
    check(a.adopt(hR3) && b.adopt(gR3) && eventually { count(lines(b), "Get found nothing") > 20 }, "activity: the new events are read")
    val shown = b.vault!!.contents.activity.size
    check(shown <= activityMaxShown().toInt(), "activity: at most ${activityMaxShown()} events are kept ($shown)")
    Thread.sleep(300)
    a.lock(); b.lock()
}

/**
 * The Mac's side of "Renaming the vault", steps 1-2 for one phone: it shows an
 * unlock code carrying [qrName], and after the session opens sends
 * `rename_request` and waits for `rename_ready`.
 */
fun renameOffer(hub: TestHub, d: Device, qrName: String, newName: String, challenge: ByteArray = hub.vault.unlockChallenge()): Pair<HubPeer, LinkedBlockingQueue<Outcome>> {
    d.renaming = null
    val out = d.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), qrName))
    val p = hub.opened.next()
    p.send(mapOf("t" to "rename_request", "challenge" to B64.encode(challenge), "name" to newName, "host" to hub.name))
    hub.expect(p, "rename_ready")
    return p to out
}

/** Wait until every one of [peers] has sent [type], in whatever order they arrive. */
fun expectAll(hub: TestHub, peers: List<HubPeer>, type: String) {
    val waiting = peers.toMutableSet()
    while (waiting.isNotEmpty()) {
        val (p, m) = hub.inbox.next()
        if (p !in waiting) continue
        if (m.type == type) waiting.remove(p)
        else if (m.type == "error" || m.type == "_closed") error("phone sent ${m.type} ${m["reason"] ?: ""} while the Mac expected $type")
    }
}

/** Steps 3-4 for the phones that are ready: `rename_commit`, their `renamed`, then `rename_done`. */
fun renameCommit(hub: TestHub, peers: List<HubPeer>) {
    peers.forEach { it.send(mapOf("t" to "rename_commit")) }
    expectAll(hub, peers, "renamed")
    peers.forEach { it.send(mapOf("t" to "rename_done")) }
}

/** Rename vault (APP-PROTOCOL.md "Renaming the vault"): the Mac hosts, the phones are guests and stay locked. */
fun renameTest(net: LocalNet) {
    val hub = TestHub("Rename Mac")
    net.fixed += HubCandidate(hub.name, hub.address)
    val a = Device("Pixel R", net)
    val b = Device("Pixel S", net)
    val (sA, sB) = setupVault(hub, a, b, "alpha")
    val (h0, g0) = hostAndJoin(a, b, "alpha")
    check(sA == Outcome.SetupDone(2) && sB == Outcome.SetupDone(3) && a.adopt(h0) && b.adopt(g0), "rename: a vault \"alpha\" on two phones, unlocked once ($h0 / $g0)")
    val kept = a.vault!!.add("kept.example", "k", "k3pt", "")
    a.vault!!.setInDecoy(a.entry(kept.id)!!, true)
    check(eventually { b.entry(kept.id) != null && b.vault!!.decoyIds() == setOf(kept.id) }, "rename: with a login, marked for the decoy")
    a.lock(); b.lock()
    val slotsA = a.store.slotCount
    val slotsB = b.store.slotCount
    val beforeA = a.stored("alpha")!!
    val beforeB = b.stored("alpha")!!
    val decoyA = a.decoyStored()!!
    val mainA = a.store.main
    fun sameState(x: VaultState?, y: VaultState) = x != null && x.vault.contentEquals(y.vault) && x.log.contentEquals(y.log) &&
        x.share.contentEquals(y.share) && x.deviceId == y.deviceId && x.names == y.names

    // ---- cancelled after only one phone is ready ----
    val (pC, outC) = renameOffer(hub, a, "alpha", "beta")
    check(a.renaming == "beta" && a.vault == null, "rename: the phone shows Renaming vault with the new name, and does not unlock")
    check(a.stored("beta") == null && a.store.slotCount == slotsA, "rename: ready, and nothing is written yet")
    a.engine.cancel()
    check(outC.next() == Outcome.Cancelled && sameState(a.stored("alpha"), beforeA) && a.stored("beta") == null && a.store.slotCount == slotsA,
        "rename: cancelled with one phone ready, nothing changed on that phone")
    pC.conn.close()
    val (pE, outE) = renameOffer(hub, a, "alpha", "beta")
    pE.send(mapOf("t" to "error", "reason" to "cancelled"))
    check(outE.next() == Outcome.Failed("cancelled") && sameState(a.stored("alpha"), beforeA) && a.stored("beta") == null && a.store.slotCount == slotsA,
        "rename: cancelled on the Mac before commit, nothing changed either")
    pE.conn.close()
    val outX = a.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), "alpha"))
    val pX = hub.opened.next()
    pX.send(mapOf("t" to "rename_request", "challenge" to B64.encode(hub.decoyVault.unlockChallenge()), "name" to "beta", "host" to hub.name))
    hub.expect(pX, "error")
    check(outX.next() == Outcome.Failed("challenge does not match this vault") && a.stored("beta") == null, "rename: a challenge that is not the found vault's is refused")
    pX.conn.close()

    // ---- started from the decoy (the Mac was unlocked with another name) ----
    val decoyChallenge = hub.decoyVault.unlockChallenge()
    val approvals = a.approvals
    val (pD1, outD1) = renameOffer(hub, a, "not alpha", "gamma", decoyChallenge)
    val (pD2, outD2) = renameOffer(hub, b, "not alpha", "gamma", decoyChallenge)
    renameCommit(hub, listOf(pD1, pD2))
    val rD1 = outD1.next(); val rD2 = outD2.next()
    check(rD1 is Outcome.Renamed && rD1.newName == "gamma" && rD2 is Outcome.Renamed && a.renaming == "gamma" && a.approvals - approvals == 1,
        "rename in the decoy: the same messages, screens and result, with one approval ($rD1 / $rD2)")
    val decoyAfter = a.decoyStored()!!
    check(a.stored("gamma") == null && b.stored("gamma") == null && sameState(a.stored("alpha"), beforeA) && sameState(b.stored("alpha"), beforeB) &&
        decoyAfter.vault.contentEquals(decoyA.vault) && decoyAfter.log.contentEquals(decoyA.log) &&
        a.store.slotCount == slotsA && b.store.slotCount == slotsB, "rename in the decoy: no phone wrote or removed anything")
    check("gamma" !in rD1.toString(), "rename: the outcome's text (which the app logs) does not hold the name")

    // ---- the real rename: both phones ----
    val (p1, out1) = renameOffer(hub, a, "alpha", "  Beta ")
    val (p2, out2) = renameOffer(hub, b, "alpha", "  Beta ")
    check(a.stored("beta") == null && b.stored("beta") == null, "rename: both phones ready, nothing written before commit")
    p1.send(mapOf("t" to "rename_commit")); p2.send(mapOf("t" to "rename_commit"))
    expectAll(hub, listOf(p1, p2), "renamed")
    check(sameState(a.stored("beta"), beforeA) && sameState(a.stored("alpha"), beforeA) && a.store.slotCount == slotsA + 1,
        "rename: after commit the vault is in the new slot and the old slot is still there")
    p1.send(mapOf("t" to "rename_done")); p2.send(mapOf("t" to "rename_done"))
    val r1 = out1.next(); val r2 = out2.next()
    check(r1 is Outcome.Renamed && r1.newName == "beta" && r2 is Outcome.Renamed && a.vault == null, "rename: both phones end with Renamed and the new name, still locked ($r1 / $r2)")
    check(sameState(a.stored("beta"), beforeA) && sameState(b.stored("beta"), beforeB) && a.stored("beta")!!.deviceId == 2 && b.stored("beta")!!.deviceId == 3,
        "rename: the new name opens the real vault, with the same log, share and device id")
    check(a.stored("alpha") == null && b.stored("alpha") == null && a.store.slotCount == slotsA && b.store.slotCount == slotsB,
        "rename: the old slot is gone and no filler is written: the slot count is what it was before the rename")
    a.biometrics()
    val oldNow = a.vaults.locate("alpha")
    val newNow = a.vaults.locate("beta")
    check(oldNow.isDecoy && oldNow.slot.state!!.vault.contentEquals(decoyA.vault) && !newNow.isDecoy && newNow.decoy?.state != null &&
        a.store.main === mainA && a.vaults.isMain(beforeA.vault), "rename: the old name now opens the decoy; the decoy slot and the main vault's files stayed")
    oldNow.close(); newNow.close()
    val (hN, gN) = hostAndJoin(a, b, "beta")
    check(a.adopt(hN) && b.adopt(gN) && !a.vault!!.isDecoy && eventually { a.entry(kept.id)?.password == "k3pt" && same(a.entries(), b.entries()) && a.vault!!.decoyIds() == setOf(kept.id) },
        "rename: an unlock under the new name works and has the vault's entries ($hN / $gN)")
    a.lock(); b.lock()
    val (hO, gO) = hostAndJoin(b, a, "alpha")
    check(b.adopt(hO) && a.adopt(gO) && a.vault!!.isDecoy && b.vault!!.isDecoy && eventually { a.entries().singleOrNull()?.id == kept.id },
        "rename: an unlock under the old name opens the decoy on both ($hO / $gO)")
    a.lock(); b.lock()

    // ---- a new name that is the current name: nothing moves ----
    val nowA = a.stored("beta")!!
    val slotsNow = a.store.slotCount
    val (pS, outS) = renameOffer(hub, a, "beta", "BETA")
    renameCommit(hub, listOf(pS))
    val rS = outS.next()
    check(rS is Outcome.Renamed && sameState(a.stored("beta"), nowA) && a.store.slotCount == slotsNow, "rename to the same name: same messages, nothing written or removed ($rS)")

    // ---- the connection is lost after `renamed`, before `rename_done` ----
    val (pL, outL) = renameOffer(hub, a, "beta", "delta")
    pL.send(mapOf("t" to "rename_commit"))
    hub.expect(pL, "renamed")
    a.engine.cancel() // too late to cancel: the vault is in both slots
    pL.conn.close()
    val rL = outL.next()
    check(rL == Outcome.Failed("connection closed"), "rename: a connection lost after renamed ends as failed, not cancelled ($rL)")
    a.biometrics()
    val viaOld = a.vaults.locate("beta")
    val viaNew = a.vaults.locate("delta")
    check(!viaOld.isDecoy && !viaNew.isDecoy && sameState(viaOld.slot.state, nowA) && sameState(viaNew.slot.state, nowA) && a.store.slotCount == slotsNow + 1,
        "rename: without rename_done the phone keeps both slots, and both names open the real vault")
    viaOld.close(); viaNew.close()
    val (hB, gB) = hostAndJoin(a, b, "beta")
    check(a.adopt(hB) && b.adopt(gB) && !a.vault!!.isDecoy && !b.vault!!.isDecoy && eventually { same(a.entries(), b.entries()) && a.entry(kept.id) != null },
        "rename: and the name both phones have still unlocks the vault between them ($hB / $gB)")
    a.lock(); b.lock()
}

/**
 * The Mac's side of "Adding a device", written from the document: [survivor]
 * scans an unlock code carrying [qrName], then [newPhone] scans the reshare
 * code. [decoy]: the Mac has the decoy vault open, so it runs steps 1-7 and
 * then fails with "Could not add the device". Returns both phones' outcomes
 * and the id the new phone took.
 */
fun hubAddDevice(hub: TestHub, survivor: Device, newPhone: Device, qrName: String, decoy: Boolean): Triple<Outcome, Outcome, Int> {
    val vault = if (decoy) hub.decoyVault else hub.vault
    // 1. The phone that still has the vault: an ordinary unlock session.
    val outS = survivor.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), qrName))
    val pS = hub.opened.next()
    val s = hub.roster.entries.first { it.value.contentEquals(pS.session.peerIdentity()) }.key
    if (s != 2 && s != 3) error("survivor id $s")
    val lost = 5 - s
    pS.id = s
    pS.send(mapOf("t" to "add_request", "challenge" to B64.encode(vault.unlockChallenge()), "host" to hub.name))
    hub.expect(pS, "add_ready")

    // 2. The new phone: unpinned, like setup.
    val outN = newPhone.scan(hub.offer(SessionPurpose.RESHARE, null, qrName))
    val pN = hub.opened.next()
    hub.expect(pN, "confirmed")
    val newKey = pN.session.peerIdentity()
    if (newKey.contentEquals(hub.identity.publicKey()) || newKey.contentEquals(hub.roster.getValue(s))) error("not a new phone")
    pN.id = lost
    pN.send(mapOf("t" to "assigned", "device_id" to lost))

    // 3. The new roster, and the key shares as they are now.
    val roster = hub.roster + (lost to newKey)
    val oldPublic = hub.share.publicShares()
    val rosterMsg = mapOf("t" to "roster", "devices" to roster.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) },
        "public_shares" to B64.encode(oldPublic))
    pS.send(rosterMsg); pN.send(rosterMsg)

    // 4-7. Relay the peer link; the dealings; the shares; ready.
    val participants = byteArrayOf(1, s.toByte())
    val me = ReshareSession(hub.share, participants)
    val dealings = mutableMapOf(1 to me.dealing())
    val mine = mutableMapOf<UByte, ByteArray>(1u.toUByte() to me.shareFor(1u))
    val readyKeys = mutableMapOf<Int, ByteArray>()
    val peers = mapOf(s to pS, lost to pN)
    var relayed = 0
    while (readyKeys.size < 2 || mine.size < 2) {
        val (p, m) = hub.inbox.next()
        if (p !== pS && p !== pN) continue // earlier connections going away
        when (m.type) {
            "relay" -> {
                @Suppress("UNCHECKED_CAST")
                peers.getValue((m["to"] as Number).toInt()).send(mapOf("t" to "relay", "from" to p.id, "m" to (m["m"] as JsonObject)))
                relayed++
            }
            "dealing" -> {
                if (p !== pS) error("the new phone dealt")
                dealings[s] = m.bytes("dealing")
                val all = mapOf("t" to "dealings", "dealings" to dealings.mapKeys { it.key.toString() }.mapValues { B64.encode(it.value) })
                pS.send(all); pN.send(all)
                pS.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(me.shareFor(s.toUByte()))))
                pN.send(mapOf("t" to "share", "from" to 1, "share" to B64.encode(me.shareFor(lost.toUByte()))))
            }
            "share" -> {
                if (p !== pS || (m["from"] as Number).toInt() != s) error("share from the wrong device")
                mine[s.toUByte()] = m.bytes("share")
            }
            "ready" -> readyKeys[p.id] = m.bytes("vault_key")
            "error", "_closed" -> error("phone ${p.id} sent ${m.type} ${m["reason"] ?: ""}")
        }
    }
    val share = reshareFinalize(1u, oldPublic, participants, listOf(1, s).map { dealings.getValue(it) }, mine)
    if (!share.vaultPublicKey().contentEquals(hub.share.vaultPublicKey()) || readyKeys.values.any { !it.contentEquals(share.vaultPublicKey()) }) {
        error("vault key mismatch")
    }
    if (relayed != 4) error("expected 4 relayed peer messages (offer, response, finish, share), got $relayed")

    // The decoy vault ends here: nothing is saved anywhere.
    if (decoy) {
        listOf(pS, pN).forEach { it.send(mapOf("t" to "error", "reason" to "Could not add the device")); it.conn.close() }
        return Triple(outS.next(), outN.next(), lost)
    }

    // 8. The new phone saves first.
    pN.send(mapOf("t" to "vault", "vault" to B64.encode(hub.vault.toBytes()), "decoy" to B64.encode(hub.decoyVault.toBytes())))
    hub.expect(pN, "saved")
    // 9. The Mac, then the other phone.
    hub.share = share
    hub.roster = roster
    pS.send(mapOf("t" to "add_commit"))
    hub.expect(pS, "saved")
    // 10.
    listOf(pS, pN).forEach { it.send(mapOf("t" to "done")); it.conn.close() }
    return Triple(outS.next(), outN.next(), lost)
}

/** Add device (APP-PROTOCOL.md "Adding a device"): the Mac hosts; a new phone takes the lost phone's place. */
fun addDeviceTest(net: LocalNet) {
    val hub = TestHub("Add Mac")
    net.fixed += HubCandidate(hub.name, hub.address)
    val a = Device("Pixel Kept", net)
    val lostPhone = Device("Pixel Lost", net)
    val (sA, sL) = setupVault(hub, a, lostPhone, "main")
    check(sA == Outcome.SetupDone(2) && sL == Outcome.SetupDone(3), "add device: a vault on two phones ($sA / $sL)")
    // The phones know each other's names; the Mac has a login.
    val (h0, g0) = hostAndJoin(a, lostPhone)
    check(a.adopt(h0) && lostPhone.adopt(g0), "add device: the two phones unlock together once ($h0 / $g0)")
    a.lock(); lostPhone.lock()
    val l = unlockWithHub(hub, a)
    val kept = login("kept.example", "k", "k3pt")
    l.save(kept)
    check(eventually { a.entry(kept.id) != null && same(a.entries(), hub.entries()) }, "add device: the Mac and the phone share a login")
    a.lock()
    check(eventually { l.ended != null }, "add device: the phone locked")
    val epoch = hub.share.epoch()
    val key = hub.share.vaultPublicKey()
    val oldRoster = hub.roster
    val lostState = lostPhone.stored("main")!!
    val beforeA = a.stored("main")!!
    val decoyBeforeA = a.decoyStored()!!

    // ---- from the decoy vault: the same steps, then a failure, and nothing changes ----
    val spare = Device("Pixel Spare", net)
    val spareSlots = spare.store.slotCount
    val (dS, dN, _) = hubAddDevice(hub, a, spare, "not the name", decoy = true)
    check(dS == Outcome.Failed("Could not add the device") && dN == Outcome.Failed("Could not add the device") && a.adding && spare.addingHere,
        "add device from the decoy vault: the same screens, then \"Could not add the device\" on both phones ($dS / $dN)")
    val afterA = a.stored("main")!!
    val decoyAfterA = a.decoyStored()!!
    check(afterA.share.contentEquals(beforeA.share) && decoyAfterA.share.contentEquals(decoyBeforeA.share) &&
        spare.store.slotCount == spareSlots && spare.decoyStored() == null && spare.stored("main") == null && !spare.vaults.hasMain() &&
        hub.share.epoch() == epoch, "add device from the decoy vault: nothing was saved on any device")

    // ---- the real run ----
    a.adding = false
    val newPhone = Device("Pixel New", net)
    val approvals = a.approvals
    val newApprovals = newPhone.approvals
    val (rS, rN, lost) = hubAddDevice(hub, a, newPhone, "main", decoy = false)
    check(rS == Outcome.Added && rN == Outcome.AddedHere(3) && lost == 3 && a.adding && newPhone.addingHere,
        "add device: \"Phone added\" on the phone that has the vault and on the new phone ($rS / $rN)")
    check(a.approvals - approvals == 1 && newPhone.approvals - newApprovals == 1, "add device: one approval on each phone, right after its scan")
    check("main" !in rS.toString() && "main" !in rN.toString(), "add device: the outcomes' text (which the app logs) holds no vault name")
    val added = newPhone.stored("main")!!
    val kept2 = a.stored("main")!!
    check(added.deviceId == 3 && kept2.deviceId == 2, "add device: the new phone took the lost phone's id")
    fun sameRoster(x: Map<Int, ByteArray>, y: Map<Int, ByteArray>) = x.keys == y.keys && x.all { (k, v) -> v.contentEquals(y.getValue(k)) }
    check(sameRoster(hub.roster, kept2.roster) && sameRoster(hub.roster, added.roster) && hub.roster.getValue(3).contentEquals(newPhone.identity.publicKey()) &&
        hub.roster.getValue(1).contentEquals(oldRoster.getValue(1)) && hub.roster.getValue(2).contentEquals(oldRoster.getValue(2)),
        "add device: all three hold the new roster, with only the lost phone's key changed")
    val shares = listOf(hub.share, KeyShare.fromBytes(kept2.share), KeyShare.fromBytes(added.share))
    check(shares.all { it.epoch() == epoch + 1u && it.vaultPublicKey().contentEquals(key) },
        "add device: every share moved to the next epoch (${shares.map { it.epoch() }}); the vault key is the same")
    check(added.vault.contentEquals(hub.vault.toBytes()) && newPhone.vaults.isMain(hub.vault.toBytes()) && VaultLog.fromBytes(added.log).count() == 0uL,
        "add device: the new phone holds the same vault, as its main vault, with an empty log")
    val keptLog = kept2.log.contentEquals(beforeA.log) && kept2.vault.contentEquals(beforeA.vault) && beforeA.names[3] == "Pixel Lost" && kept2.names[3] == null && kept2.names[1] == beforeA.names[1]
    check(keptLog, "add device: the phone that has the vault keeps its vault and log; the lost phone's name is dropped")
    val decoyA = a.decoyStored()!!
    val decoyN = newPhone.decoyStored()!!
    check(decoyA.share.contentEquals(kept2.share) && sameRoster(decoyA.roster, hub.roster) && decoyA.vault.contentEquals(decoyBeforeA.vault) &&
        decoyA.log.contentEquals(decoyBeforeA.log) && decoyN.vault.contentEquals(hub.decoyVault.toBytes()) && decoyN.share.contentEquals(added.share),
        "add device: the decoy slots hold the new share and roster (and the decoy vault the Mac sent, on the new phone)")

    // ---- the vault works with the new phone ----
    val fresh = unlockWithHub(hub, newPhone)
    check(eventually { newPhone.entry(kept.id)?.password == "k3pt" && same(newPhone.entries(), hub.entries()) },
        "add device: the Mac and the new phone unlock together, and the entries reach the new phone")
    newPhone.lock()
    check(eventually { fresh.ended != null }, "add device: the new phone locked")
    val (h1, g1) = hostAndJoin(newPhone, a)
    check(newPhone.adopt(h1) && a.adopt(g1) && eventually { same(a.entries(), newPhone.entries()) && a.entry(kept.id) != null },
        "add device: the other phone and the new phone unlock together ($h1 / $g1)")
    newPhone.lock(); a.lock()
    val (h2, g2) = hostAndJoin(a, newPhone, "not the name")
    check(a.adopt(h2) && newPhone.adopt(g2) && a.vault!!.isDecoy && newPhone.vault!!.isDecoy, "add device: the decoy vault opens with the new phone too ($h2 / $g2)")
    a.lock(); newPhone.lock()

    // ---- Tailscale: addresses learned during an unlock ----
    check(Tailnet.isTailnet("100.64.0.1") && Tailnet.isTailnet("100.127.255.254") && !Tailnet.isTailnet("100.128.0.1") &&
        !Tailnet.isTailnet("192.168.1.2") && Tailnet.isTailnet("fd7a:115c:a1e0::1") && !Tailnet.isTailnet("fd00::1") &&
        !Tailnet.isTailnet("example.com"), "tailscale: only Tailscale's address ranges count")
    check(Tailnet.parse(listOf("100.64.0.1", "10.0.0.1", 5, "100.64.0.1", "100.64.0.2", "100.64.0.3", "100.64.0.4", "100.64.0.5")) ==
        listOf("100.64.0.1", "100.64.0.2", "100.64.0.3", "100.64.0.4"), "tailscale: received addresses are Tailscale only, no repeats, at most 4")
    check(a.stored("main")!!.addrs.isEmpty(), "tailscale: without it no addresses are kept")
    Tailnet.testAddresses = listOf("100.100.1.2", "fd7a:115c:a1e0::12")
    val (t1, u1) = hostAndJoin(a, newPhone)
    check(a.adopt(t1) && newPhone.adopt(u1), "tailscale: the phones unlock together ($t1 / $u1)")
    a.lock(); newPhone.lock()
    Tailnet.testAddresses = null
    val want = listOf("100.100.1.2", "fd7a:115c:a1e0::12")
    check(eventually { a.stored("main")!!.addrs[3] == want && newPhone.stored("main")!!.addrs[2] == want },
        "tailscale: each keeps the other's addresses, inside the slot")
    val (t2, u2) = hostAndJoin(a, newPhone)
    check(a.adopt(t2) && newPhone.adopt(u2), "tailscale: and again without Tailscale")
    a.lock(); newPhone.lock()
    check(a.stored("main")!!.addrs[3] == want && Tailnet.hubs(want, "x").all { it.address.port == Tailnet.PORT },
        "tailscale: the known addresses stay, tried on port ${Tailnet.PORT}")

    // ---- the lost phone can no longer unlock ----
    check(lostPhone.stored("main")!!.share.contentEquals(lostState.share) && KeyShare.fromBytes(lostState.share).epoch() == epoch,
        "add device: the lost phone still holds its old share")
    val outL = lostPhone.scan(hub.offer(SessionPurpose.UNLOCK, hub.others()))
    check(outL.next() is Outcome.Failed && hub.opened.isEmpty(), "add device: the lost phone can no longer unlock with the Mac")
    val challenge = hub.vault.unlockChallenge()
    check(throws<VultiException> {
        hub.vault.unlock(hub.share.publicShares(), listOf(hub.share.partialUnlock(challenge), KeyShare.fromBytes(lostState.share).partialUnlock(challenge)))
    }, "add device: and its old share no longer combines with the Mac's")
    val (h3, g3) = hostAndJoin(a, lostPhone)
    check(h3 == Outcome.Failed("unknown device") && g3 is Outcome.Failed, "add device: nor with the other phone ($h3 / $g3)")

    // ---- a phone hosts: the two phones replace the lost Mac ----
    // From the decoy vault first: every screen the same, then a failure everywhere, nothing saved.
    val standIn = Device("Pixel Stand-in", net)
    val hostedDecoy = phoneAddDevice(newPhone, a, standIn, "not the name")
    check(hostedDecoy.toList().all { it == Outcome.Failed("Could not add the device") } && standIn.stored("main") == null &&
        a.stored("main")!!.share.contentEquals(kept2.share) && newPhone.stored("main")!!.share.contentEquals(added.share),
        "add device hosted by a phone, from the decoy vault: \"Could not add the device\" on all three, nothing saved ($hostedDecoy)")
    a.adding = false; a.addingFor = null
    listOf(newPhone, a, standIn).forEach { it.joins.clear() }
    val (hH, hS, hN) = phoneAddDevice(newPhone, a, standIn, "main")
    val allJoined = JoinProgress(mapOf(1 to "Pixel Stand-in", 2 to "Pixel Kept", 3 to "Pixel New"), newcomer = 1, complete = true)
    check(listOf(newPhone, a, standIn).all { it.joins.last() == allJoined } &&
        listOf(newPhone, a, standIn).all { d -> d.joins.dropLast(1).none { it.complete || it.edge(1, 2) || it.edge(1, 3) } } &&
        standIn.joins.first() == JoinProgress(mapOf(1 to "Pixel Stand-in"), newcomer = 1),
        "add device hosted by a phone: the picture ends complete with all three names, the new device's lines last")
    check(a.stored("main")!!.names[1] == "Pixel Stand-in" && newPhone.stored("main")!!.names[1] == "Pixel Stand-in" &&
        standIn.stored("main")!!.names == mapOf(2 to "Pixel Kept", 3 to "Pixel New"),
        "add device: the new device's name is kept, and it learns the others'")
    check(hH == Outcome.AddedDevice(1) && hS == Outcome.Added && hN == Outcome.AddedHere(1) && a.addingFor == "Pixel New",
        "add device hosted by a phone: the new device takes the lost Mac's id 1 ($hH / $hS / $hN)")
    val m = standIn.stored("main")!!
    val p2 = a.stored("main")!!
    val p3 = newPhone.stored("main")!!
    check(sameRoster(m.roster, p2.roster) && sameRoster(m.roster, p3.roster) && m.roster.getValue(1).contentEquals(standIn.identity.publicKey()) &&
        m.roster.getValue(2).contentEquals(a.identity.publicKey()) && m.roster.getValue(3).contentEquals(newPhone.identity.publicKey()),
        "add device hosted by a phone: all three hold the roster with the replacement as device 1")
    val shares2 = listOf(m, p2, p3).map { KeyShare.fromBytes(it.share) }
    check(shares2.all { it.epoch() == epoch + 2u && it.vaultPublicKey().contentEquals(key) } && shares2.map { it.deviceId().toInt() } == listOf(1, 2, 3),
        "add device hosted by a phone: the shares moved on once more; the vault key is the same")
    check(m.vault.contentEquals(hub.vault.toBytes()) && standIn.decoyStored()!!.share.contentEquals(m.share),
        "add device hosted by a phone: the replacement holds the vault, and its decoy slot the new share")
    val (h4, g4) = hostAndJoin(standIn, a)
    check(standIn.adopt(h4) && a.adopt(g4) && eventually { standIn.entry(kept.id)?.password == "k3pt" && same(standIn.entries(), a.entries()) },
        "add device hosted by a phone: the replacement unlocks with a phone and gets the entries ($h4 / $g4)")
    standIn.lock(); a.lock()
    val outM = a.scan(hub.offer(SessionPurpose.UNLOCK, hub.others()))
    check(outM.next() is Outcome.Failed && hub.opened.isEmpty(), "add device hosted by a phone: the lost Mac can no longer unlock")
}

/**
 * Settings, Add device on [host] (an Android phone): [survivor] scans the
 * first code, [newDevice] the second. Returns the three outcomes.
 */
fun phoneAddDevice(host: Device, survivor: Device, newDevice: Device, vaultName: String): Triple<Outcome, Outcome, Outcome> {
    host.addQrs.clear()
    val outH = host.addDevice(vaultName)
    val (step1, qr1) = host.addQrs.next()
    val outS = survivor.scan(qr1)
    val (step2, qr2) = host.addQrs.next()
    val outN = newDevice.scan(qr2)
    if (step1 != 1 || step2 != 2) error("add device codes out of order")
    return Triple(outH.next(), outS.next(), outN.next())
}

/** The main vault's privileges, delete, and a vault from before slots. */
fun vaultsTest(net: LocalNet, a: Device, b: Device) {
    val slotsB = b.store.slotCount
    val mainBytes = a.stored("main")!!.vault

    // ---- Settings: Use for Get and Add ----
    val (hM, gM) = hostAndJoin(a, b)
    check(a.adopt(hM) && b.adopt(gM) && eventually { same(a.entries(), b.entries()) && a.vault!!.ready }, "main vault unlocks again ($hM / $gM)")
    check(eventually { !a.quick.isDirty }, "main: its unlock brings the quick store up to date")
    a.vaults.clearMain(); a.quick.locked()
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries())
    check(!a.vaults.hasMain() && a.store.quick == null && !a.quick.isDirty, "Use for Get and Add off: no main vault and no quick store")
    val writesA = a.store.quickWrites
    val rebuildsA = a.quick.rebuilds
    a.vault!!.add("notmain.example", "n", "m", "")
    a.biometrics(); a.quick.rebuildIfApproved()
    check(!a.quick.isDirty && a.quick.rebuilds == rebuildsA && a.store.quickWrites == writesA && a.store.quick == null,
        "a vault that is not main never touches the quick store")
    a.biometrics()
    check(a.quick.lookup("bank.com").isEmpty() && throws<ProtocolException> { a.quick.saveLocked("x.example", "u", "p") },
        "without a main vault Get finds nothing and a locked save is refused")
    a.biometrics()
    a.vaults.setMain(a.vault!!.vaultBytes); a.quick.locked()
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries())
    check(a.quick.rebuildIfApproved(), "Use for Get and Add on: the quick store is rebuilt from this vault")
    a.biometrics()
    check(a.quick.lookup("notmain.example").map { it.password } == listOf("m") && a.vaults.isMain(mainBytes), "Use for Get and Add on: Get answers from it again")
    val vaultBlobsB = b.vault!!.contents.blobs
    a.lock(); b.lock()

    // ---- delete vault ----
    val foreign = sealFile(randomBytes(2_000)) // a blob that is not in this vault's list
    b.store.blobs[foreign.blobId] = foreign.blob
    b.biometrics()
    b.quick.saveLocked("gone.example", "x", "y")
    b.biometrics()
    val at = b.vaults.locate("main")
    b.vaults.delete(at.slot, vaultBlobsB, at.decoy)
    check(b.store.slotCount == slotsB, "delete: a filler takes the place of the vault and of its decoy vault, the slot count stays")
    check(vaultBlobsB.isNotEmpty() && b.store.blobs.keys == setOf(foreign.blobId) && vaultBlobsB.all { a.store.blobs.containsKey(it) },
        "delete: that vault's blobs go; a blob it does not list and the other phone's blobs stay")
    check(b.stored("main") == null && b.decoyStored() == null && !b.vaults.hasMain() && b.store.quick == null && b.store.inboxCount == 0,
        "delete the main vault: its marker, quick store and inbox go too")
    check(a.stored("main") != null && a.decoyStored() != null, "delete on one phone leaves the other phone's vault and decoy")
    val hub4 = TestHub("New Mac")
    net.fixed += HubCandidate(hub4.name, hub4.address)
    val g = Device("Pixel G", net)
    val againB = b.scan(hub4.offer(SessionPurpose.PAIR, null, "fresh"))
    val setupId = randomBytes(16)
    val pB = hub4.pairOne(2, setupId)
    val againG = g.scan(hub4.offer(SessionPurpose.PAIR, null, "fresh"))
    hub4.runSetup(pB, hub4.pairOne(3, setupId), setupId)
    check(againB.next() == Outcome.SetupDone(2) && againG.next() == Outcome.SetupDone(3) && b.store.slotCount == slotsB + 2 &&
        b.vaults.isMain(hub4.vault.toBytes()), "delete: afterwards the phone can be set up with a new vault, which becomes its main vault")

    // ---- a vault stored before slots existed ----
    val old = Device("Old Pixel", net)
    val st = a.stored("main")!!
    old.store.legacy = LegacyVault(st.share, st.roster, st.vault, st.log)
    old.store.quick = a.store.quick
    check(old.vaults.isMain(st.vault) && old.store.main == null, "legacy: the old single vault serves Get and Add before it is migrated")
    val before = old.store.slotCount
    old.biometrics()
    old.vaults.migrateLegacy()
    val moved = old.stored("main")
    check(moved != null && moved.vault.contentEquals(st.vault) && moved.share.contentEquals(st.share) && old.store.legacy == null &&
        old.store.slotCount == before + 1, "legacy: the first approval moves it into the slot for \"main\" and removes the old files")
    check(old.vaults.isMain(st.vault) && old.store.main != null && old.store.quick === a.store.quick, "legacy: it is the main vault and keeps its quick store")
    old.vaults.migrateLegacy()
    check(old.store.slotCount == before + 1, "legacy: nothing more to migrate afterwards")
}

/** Unlock [host]/[guest] through a proxy, then break the connection. */
fun dropTest(host: Device, guest: Device, net: LocalNet, freeze: Boolean): Boolean {
    host.qrs.clear()
    val h = host.host("main")
    val qr = host.qrs.next()
    val proxy = Proxy(net.advertised.getValue(host.name))
    net.rewrite[host.name] = proxy.address
    val g = guest.scan(qr)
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

// ------------------------------------------------------------------ sharing

/**
 * The other person's phone, written from the document ("Phones: the `share`
 * session", guest side), to test a phone hosting: it scans [qr] at [address].
 */
class DocMember(val name: String) {
    val identity = SoftwareIdentity()
    val key = WindowKey(windowMs = 5_000)
    var member = ""
    var seq = 0L
    var roster: List<ByteArray>? = null
    var vault: ByteArray? = null
    var logins: List<Entry> = emptyList()

    /** One session. Returns the answer's type ("share_package", "share_denied", "share_removed"). */
    fun scan(address: InetSocketAddress, qr: String, saves: List<ByteArray> = emptyList()): String {
        val responder = SessionResponder(qr, identity, roster)
        val c = FrameConnection.connect(address)
        try {
            c.send(mapOf("t" to "hello", "sid" to hex(readOffer(qr).sessionId), "response" to B64.encode(responder.response())))
            val session = responder.complete(c.receive().bytes("finish"))
            fun send(m: JsonObject) = c.send(mapOf("t" to "s", "c" to B64.encode(session.seal(Json.write(m).toByteArray()))))
            send(mapOf("t" to "share_hello", "name" to name, "key" to B64.encode(key.publicKey), "member" to member,
                "mark" to (vault?.let { docMark(it) } ?: ""), "seq" to seq,
                "saves" to saves.map { B64.encode(it) }))
            while (true) {
                val f = c.receive()
                if (f.type != "s") continue
                val m = Json.parseObject(String(session.open(f.bytes("c"))))
                when (m.type) {
                    "share_denied", "share_removed" -> return m.type!!
                    "share_package" -> {
                        key.authenticate()
                        val pkg = openSharePackage(key, key.publicKey, m.bytes("package"))
                        if (member.isEmpty() || (pkg.member == member && pkg.seq.toLong() > seq)) {
                            member = pkg.member; seq = pkg.seq.toLong(); vault = pkg.vault
                            roster = pkg.roster.toSortedMap().values.toList(); logins = pkg.logins
                        }
                        send(mapOf("t" to "share_done"))
                        return "share_package"
                    }
                    "error" -> return "error"
                }
            }
        } finally {
            c.close()
        }
    }
}

/** The vault mark, from the document: the first 8 bytes of SHA-256(`Vault.toBytes()`) as 16 lowercase hex characters. */
fun docMark(vault: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(vault).copyOf(8).joinToString("") { "%02x".format(it) }

/** A save as a member makes it: `Vault.sealEntry` with the published vault. */
fun memberSave(vault: ByteArray, host: String, user: String, pw: String) = Vault.fromBytes(vault).sealEntry(login(host, user, pw))

/** Owner [owner] hosts the share QR, [guest] scans it; [answer] is the owner's to "Share with <name>?" (null: not asked). */
fun shareWith(owner: Device, guest: Device, answer: Boolean? = true): Triple<Outcome, Outcome, String?> {
    owner.qrs.clear(); owner.asked.clear()
    val h = owner.hostShare()
    val qr = owner.qrs.next()
    val g = guest.shareScan(qr)
    var asked: String? = null
    if (answer != null) {
        asked = owner.asked.poll(10, TimeUnit.SECONDS)
        owner.engine.answerShare(answer)
    }
    return Triple(h.next(), g.next(), asked ?: owner.asked.poll())
}

/** Sharing (APP-PROTOCOL.md "Sharing"): owners' phones and the test Mac as host, phones and a doc-written phone as members. */
fun shareTest(net: LocalNet) {
    val hub = TestHub("Share Mac")
    net.fixed += HubCandidate(hub.name, hub.address)
    val a = Device("Owner A", net)
    val b = Device("Owner B", net)
    val (sA, sB) = setupVault(hub, a, b, "home")
    val (h0, g0) = hostAndJoin(a, b, "home")
    check(sA == Outcome.SetupDone(2) && sB == Outcome.SetupDone(3) && a.adopt(h0) && b.adopt(g0), "share: an owner's vault on two phones, unlocked ($h0 / $g0)")
    val bank = a.vault!!.add("bank.com", "alice", "b4nk", "the notes stay home")
    val mail = a.vault!!.add("mail.example", "alice", "m41l", "")
    val wiki = a.vault!!.add("wiki.example", "", "", "a note, no password")
    val paper = a.vault!!.addFile("paper", "paper.txt", "text/plain", "never shared".toByteArray(), "")
    check(eventually { b.entry(paper.id) != null && b.entry(wiki.id) != null }, "share: four entries on both phones")
    check(a.vault!!.contents.shared == null && a.vault!!.sharedIds().isEmpty() && a.vault!!.sharedState().members.isEmpty(),
        "share: a vault that never shared has no state: nothing shared, no members")

    // ---- marking ----
    check(a.vault!!.setShared(a.entry(bank.id)!!, true) && a.vault!!.sharedIds() == setOf(bank.id) &&
        a.vault!!.contents.shared!!.createdAt > 0u, "share: Share marks a login; the state is created at the first change")
    check(eventually { b.vault!!.sharedIds() == setOf(bank.id) } && a.entries().none { it.id == "vulti-shared" },
        "share: the state syncs to the other phone, and is never an entry")
    check(throws<ProtocolException> { a.vault!!.setShared(a.entry(paper.id)!!, true) } && a.vault!!.sharedIds() == setOf(bank.id),
        "share: a file cannot be shared")
    check(!a.vault!!.setShared(a.entry(bank.id)!!, true), "share: marking twice changes nothing")
    // A Mac account member, as the Mac would add it (written from the document).
    val macMember = SharedMember(newEntryId(), "Guest account", "mac", m0Key(), ByteArray(0), 502u, nowSeconds().toULong())
    val st0 = a.vault!!.contents.shared!!
    val forged = VaultLog().also { it.add(hub.unlocked.sealEntry(hub.vault, sharedEntry(st0.copy(members = st0.members + macMember, updatedAt = st0.updatedAt + 5u)))) }
    a.vault!!.applyDelta(forged.deltaFor(VaultLog().summary()))
    a.vault!!.add("carrier.example", "c", "1", "") // takes the record to the other phone
    check(a.vault!!.sharedState().members.map { it.id } == listOf(macMember.id) && eventually { b.vault!!.sharedState().members.size == 1 },
        "share: a Mac account member made on the Mac is in the state on both phones")

    // ---- a phone joins by QR after Share ----
    // The app's window (14 s): a scan's one approval must last while the owner takes in hundreds of saves.
    val m = Device("Pixel M", net, windowMs = 14_000)
    val slotsM = m.store.slotCount
    a.qrs.clear(); a.asked.clear()
    val hq = a.hostShare()
    val shareQr = a.qrs.next()
    check(throws<VultiException> { splitQr(shareQr) } && readScan(shareQr).let { it.purpose == SessionPurpose.SHARE && it.vaultName.isEmpty() && it.qr == shareQr },
        "share: the QR is exactly the offer, with no vault name; readOffer of the whole text gives purpose share")
    val gq = m.shareScan(shareQr)
    check(a.asked.next() == "Pixel M", "share: a new phone: the owner is asked \"Share with Pixel M?\"")
    a.engine.answerShare(true)
    val ho = hq.next(); val go = gq.next()
    check(ho is Outcome.SharedWith && ho.name == "Pixel M" && go is Outcome.SharedBy && go.from == "Owner A" && !go.updated,
        "share: after Share the owner shows Shared with Pixel M, the phone Shared by Owner A ($ho / $go)")
    check(m.approvals == 1 && m.finding == "device", "share: the phone asked once, right after the scan; opening and the quick store ran under it")
    val ms = m.vaults.membership()
    check(ms != null && m.vaults.isMember() && m.vaults.sharedVault()!!.contentEquals(hub.vault.toBytes()) && !m.vaults.hasMain() && ms.key.contentEquals(m.key.publicKey) &&
        ms.mark == vaultMark(hub.vault.toBytes()) && ms.from == "Owner A" && ms.roster.keys == setOf(1, 2, 3) &&
        ms.roster.getValue(2).contentEquals(a.identity.publicKey()) && ms.roster.getValue(1).contentEquals(hub.identity.publicKey()) &&
        m.store.slotCount == slotsM, "share: the membership is stored beside the main vault's files (published vault, roster, mark), never in a slot")
    val mj = Json.parseObject(String(m.store.membership!!))
    check(mj.keys == setOf("v", "member", "from", "seq", "key", "roster", "mark", "version") && mj["v"] == 1L && (mj["mark"] as String).length == 16 &&
        (mj["version"] as Long) > 0,
        "share: the membership file has the document's fields (no owner on a phone; the package's version)")
    val phoneMember = a.vault!!.sharedState().members.firstOrNull { it.kind == "phone" }
    check(phoneMember != null && phoneMember.name == "Pixel M" && phoneMember.identity.contentEquals(m.identity.publicKey()) &&
        phoneMember.key.contentEquals(m.key.publicKey) && phoneMember.uid == 0u && phoneMember.id == ms!!.member && phoneMember.id.length == 32 &&
        a.vault!!.sharedState().members.any { it.id == macMember.id }, "share: the new member is in the state: name, phone, its device key and identity; the Mac account stays")
    check(eventually { b.vault!!.sharedState().members.size == 2 }, "share: and on the other phone")
    check(phoneMember!!.lastSeen > 0u && phoneMember.synced == sharedDigest(a.vault!!.sharedState(), a.entries()) &&
        phoneMember.sent.isEmpty() && phoneMember.sentSeq == 0uL,
        "share: on share_done the host sets lastSeen and synced (the digest the package was built from)")
    check(eventually { b.vault!!.sharedState().members.firstOrNull { it.id == phoneMember.id }?.synced == phoneMember.synced },
        "share: and the tracking syncs to the other phone")

    // ---- what a member can Get ----
    m.biometrics()
    check(m.quick.find("bank").map { it.password } == listOf("b4nk"), "share: the member's Get finds the shared login")
    m.biometrics()
    check(m.quick.lookup("mail.example").isEmpty(), "share: and not one that is not shared")
    m.biometrics()
    check(m.quick.find("paper").isEmpty() && run { m.biometrics(); m.quick.find("wiki").isEmpty() }, "share: never a file, nor a login without a password")
    check(throws<NotApprovedException> { m.quick.lookup("bank.com") }, "share: each Get needs its own approval, as on any device")

    // ---- Share all, and an update only on the next scan ----
    check(a.vault!!.currentSharedDigest() == phoneMember.synced && eventually { b.vault!!.currentSharedDigest() == phoneMember.synced },
        "share: the digest the list compares with is the member's synced on both owner phones: Up to date")
    check(a.vault!!.setShareAll(true) && a.vault!!.sharedIds() == setOf(bank.id, mail.id, a.entries().first { it.host == "carrier.example" }.id),
        "share: Share all logins shares every login with a password (no file, no note-only)")
    check(a.vault!!.currentSharedDigest() != phoneMember.synced, "share: once more is shared, that member has an update waiting")
    m.biometrics()
    check(m.quick.lookup("mail.example").isEmpty(), "share: the member has nothing new before it scans again")
    Thread.sleep(1_100) // a package's seq is now, in seconds: an update must be newer than what the member holds
    val (hu, gu, askedU) = shareWith(b, m, answer = null) // from the other owner phone: the member is known there too
    check(hu is Outcome.SharedWith && gu is Outcome.SharedBy && gu.updated && askedU == null && m.approvals == 7,
        "share: a phone that already shares gets its update with no question, from either owner phone ($hu / $gu)")
    m.biometrics()
    check(m.quick.lookup("mail.example").map { it.password } == listOf("m41l") && run { m.biometrics(); m.quick.find("bank").size == 1 },
        "share: after the scan the member gets every login")
    check(a.vault!!.setShareAll(false) && eventually { b.vault!!.sharedIds() == setOf(bank.id) }, "share: Share all off: back to what is marked")

    // ---- a member's Add reaches the owner on the next scan ----
    m.biometrics()
    val shop = m.quick.saveLocked("shop.example", "mo", "sh0p")
    m.biometrics()
    m.quick.saveLocked("bank.com", "alice", "changed-by-member")
    m.biometrics()
    check(m.store.inboxCount == 2 && m.quick.lookup("shop.example").map { it.password } == listOf("sh0p"),
        "share: a member's Add is a locked save: in its inbox, and Get finds it there at once")
    m.biometrics()
    val memberUnsynced = m.quick.unsynced()
    check(m.vaults.unsyncedCount() == 2 && memberUnsynced.changes.map { "${it.site} ${it.what} ${it.shared}" } ==
        listOf("bank.com Added true", "shop.example Added true") && m.store.noteCount == 2,
        "unsynced: a member's saves are its unsynced changes, listed as saved for the owner")
    Thread.sleep(1_100)
    val (ha, ga, _) = shareWith(a, m, answer = null)
    check(m.vaults.unsyncedCount() == 0 && m.store.noteCount == 0, "unsynced: delivered saves take their notes with them")
    check(ha is Outcome.SharedWith && ga is Outcome.SharedBy && m.store.inboxCount == 0, "share: the next scan delivers the saves; the inbox is empty ($ha / $ga)")
    val shopEntry = a.entries().firstOrNull { it.host == "shop.example" }
    check(shopEntry != null && shopEntry.password == "sh0p" && shopEntry.id in a.vault!!.sharedIds(),
        "share: the new login became an entry and is shared at once")
    check(a.vault!!.contents.pending.any { it.host == "bank.com" && it.password == "changed-by-member" } && a.entry(bank.id)!!.password == "b4nk",
        "share: a change to an existing login is a pending save; the login is unchanged")
    m.biometrics()
    check(m.quick.lookup("shop.example").map { it.password } == listOf("sh0p") && run { m.biometrics(); m.quick.lookup("bank.com").map { it.password } == listOf("b4nk") },
        "share: the member's quick store is rebuilt from the package: its Add is there, its change is not")
    check(eventually { b.entry(shopEntry!!.id) != null && shopEntry.id in b.vault!!.sharedIds() }, "share: the other owner phone has the login, shared")

    // ---- a package sealed for one member does not open on another ----
    val other = Device("Pixel Q", net)
    val sealedForM = a.vault!!.sharePackage(phoneMember!!, "Owner A")
    other.key.authenticate(); m.key.authenticate()
    check(throws<VultiException> { openSharePackage(other.key, other.key.publicKey, sealedForM) } &&
        throws<VultiException> { openSharePackage(other.key, m.key.publicKey, sealedForM) } &&
        openSharePackage(m.key, m.key.publicKey, sealedForM).member == phoneMember.id,
        "share: a package sealed for one member does not open with another device's key")

    // ---- Don't, and a phone with its own vault ----
    val (hd, gd, askedD) = shareWith(a, other, answer = false)
    check(askedD == "Pixel Q" && hd == Outcome.Denied && gd == Outcome.NotShared && !other.vaults.isMember() && !other.vaults.hasMain(),
        "share: after Don't the phone is refused (share_denied: Not shared) and keeps nothing ($hd / $gd)")
    check(a.vault!!.sharedState().members.none { it.name == "Pixel Q" }, "share: and is not a member")
    a.qrs.clear()
    val hv = a.hostShare()
    val qrV = a.qrs.next()
    check(b.store.main != null && b.shareScan(qrV).next() == Outcome.NotShared && hv.next() == Outcome.Failed("own vault") &&
        !b.vaults.isMember(), "share: one of the vault's own phones is refused, nothing asked")
    a.qrs.clear()
    val hc = a.hostShare()
    a.qrs.next()
    a.engine.cancel()
    check(hc.next() == Outcome.Cancelled, "share: Cancel on the owner's QR stops it")

    // ---- pinning: a member only reaches its own owner ----
    val stranger = TestHub("Stranger Mac")
    net.fixed += HubCandidate(stranger.name, stranger.address)
    check(m.shareScan(stranger.shareOffer()).next() == Outcome.Failed("unknown device") && stranger.opened.isEmpty() && m.vaults.isMember(),
        "share: a member cannot reach a different owner: the QR is refused before connecting")

    // ---- the test Mac as host; an older package is ignored ----
    a.lock(); b.lock()
    var link = unlockWithHub(hub, a, "home")
    check(eventually { hub.sharedState()?.members?.size == 2 && hub.entries().any { it.id == shopEntry!!.id } }, "share: the Mac catches up with the state and the member's login")
    a.lock()
    check(eventually { link.ended == "bye" || link.ended == "closed" }, "share: the phone locks; the Mac's link has stopped reading (${link.ended})")
    val heldQuick = m.store.sharedQuick
    val seqBefore = m.vaults.membership()!!.seq
    val versionBefore = m.vaults.membership()!!.version
    hub.changeShared { it.copy(ids = it.ids + mail.id) }
    val outOld = m.shareScan(hub.shareOffer())
    // The same version as the member's, and an older seq: not newer.
    val older = hub.serveShare(hub.opened.next(), seq = seqBefore - 100, version = versionBefore)
    val oOld = outOld.next()
    check(older == "shared" && oOld is Outcome.SharedBy && m.store.sharedQuick === heldQuick && m.vaults.membership()!!.seq == seqBefore,
        "share: a package not newer than the one the member has is ignored ($oOld)")
    m.biometrics()
    check(m.quick.lookup("mail.example").isEmpty(), "share: so the member still has the older logins")
    m.biometrics()
    m.quick.saveLocked("macsave.example", "z", "1")
    val outNew = m.shareScan(hub.shareOffer())
    val newer = hub.serveShare(hub.opened.next(), seq = seqBefore + 100)
    val oNew = outNew.next()
    check(newer == "shared" && oNew is Outcome.SharedBy && oNew.updated && oNew.from == hub.name && m.vaults.membership()!!.seq == seqBefore + 100,
        "share: a newer package from the Mac (written from the document) is taken ($oNew)")
    m.biometrics()
    check(m.quick.lookup("mail.example").map { it.password } == listOf("m41l") && hub.lastSaves.size == 1 &&
        hub.entries().any { it.host == "macsave.example" } && m.store.inboxCount == 0,
        "share: the member's save reached the Mac too, and the Mac's change reached the member")

    // ---- more than 256 saves; an oversize save ----
    val main = m.store.shared!!
    val mark = Vaults.inboxMark(main)
    repeat(300) { i -> m.store.addInbox(mark + memberSave(main, "bulk$i.example", "u", "p$i")) }
    m.store.addInbox(mark + ByteArray(70_000))
    val outBulk = m.shareScan(hub.shareOffer())
    hub.serveShare(hub.opened.next(), seq = seqBefore + 200)
    check(outBulk.next() is Outcome.SharedBy && hub.lastSaves.size == 256 && hub.lastSaves.all { it.size <= 65_536 } && m.store.inboxCount == 44,
        "share: a member sends at most 256 saves at a time and never an oversize one; the rest wait (${hub.lastSaves.size} sent, ${m.store.inboxCount} left)")
    val outRest = m.shareScan(hub.shareOffer())
    hub.serveShare(hub.opened.next(), seq = seqBefore + 300)
    check(outRest.next() is Outcome.SharedBy && hub.lastSaves.size == 44 && m.store.inboxCount == 0 &&
        hub.entries().count { it.host.startsWith("bulk") } == 300, "share: the next scan delivers the rest")

    // A phone owner takes in only the first 256 of a member's saves, each at most 65536 bytes (a doc-written member).
    link = unlockWithHub(hub, a, "home")
    check(eventually { a.entries().count { it.host.startsWith("bulk") } == 300 }, "share: the owner phone has the Mac's logins")
    check(eventually { a.link?.linked == true }, "share: the owner phone is linked to the Mac (phone: ${a.link?.endReason}, Mac: ${link.ended})")
    a.link!!.bye() // stays unlocked, not linked
    // "closed" too: the Mac's pings can still be unread when the phone closes, and a reset may beat the bye.
    check(eventually { link.ended == "bye" || link.ended == "closed" } && a.vault != null && a.link?.linked != true,
        "share: the phone leaves the link and stays unlocked (${link.ended})")
    val doc = DocMember("Doc Phone")
    a.qrs.clear(); a.asked.clear()
    var hDoc = a.hostShare()
    var qrDoc = a.qrs.next()
    val first = thread { a.asked.next(); a.engine.answerShare(true) }
    check(doc.scan(net.advertised.getValue("Owner A"), qrDoc) == "share_package" && doc.member.isNotEmpty() &&
        doc.logins.map { it.id }.toSet() == a.vault!!.sharedIds() && doc.logins.all { it.notes.isEmpty() && it.file == null } &&
        hDoc.next() is Outcome.SharedWith, "share: a phone host answers a member phone written from the document; logins carry no notes")
    first.join()
    val docSaves = listOf(ByteArray(70_000) { 1 }) + (0 until 299).map { memberSave(doc.vault!!, "doc$it.example", "d", "p$it") }
    a.qrs.clear(); a.asked.clear()
    hDoc = a.hostShare()
    qrDoc = a.qrs.next()
    val docSeq = doc.seq
    Thread.sleep(1_100) // seq is in seconds
    check(doc.scan(net.advertised.getValue("Owner A"), qrDoc, docSaves) == "share_package" && hDoc.next() is Outcome.SharedWith && a.asked.isEmpty(),
        "share: a known member is answered with no question")
    val docEntries = a.entries().filter { it.host.startsWith("doc") }.map { it.host }.toSet()
    check(docEntries == (0 until 255).map { "doc$it.example" }.toSet() && doc.seq > docSeq &&
        (0 until 255).all { i -> a.entries().first { it.host == "doc$i.example" }.id in a.vault!!.sharedIds() },
        "share: of more than 256 saves only the first 256 are taken; the oversize one is skipped (${docEntries.size} entries)")
    check(doc.logins.any { it.host == "doc0.example" } && doc.logins.none { it.host == "doc255.example" },
        "share: the package is made after the take-in, so the member's new logins are in it")

    // ---- removed ----
    check(a.vault!!.removeMember(phoneMember.id) && a.vault!!.sharedState().members.none { it.id == phoneMember.id }, "share: Remove takes the phone out of the state")
    val (hr, gr, _) = shareWith(a, m, answer = null)
    check(hr == Outcome.Failed("not a member") && gr == Outcome.NoLongerShared, "share: a removed phone gets share_removed ($hr / $gr)")
    check(!m.vaults.isMember() && m.store.shared == null && m.store.sharedQuick == null && m.store.pkg == null &&
        m.store.inboxCount == 0 && m.store.membership == null,
        "share: and leaves: no membership, published vault, quick store or inbox")
    m.biometrics()
    check(m.quick.lookup("bank.com").isEmpty(), "share: Get finds nothing after leaving")
    check(a.vault!!.sharedState().members.any { it.id == macMember.id && it.kind == "mac" && it.uid == 502u && it.key.contentEquals(macMember.key) && it.identity.isEmpty() },
        "share: the Mac account member survived every edit made on the phone (marks, share all, add, take-in, remove)")
    a.lock()

    // ---- the decoy vault shares on its own state ----
    val (hR, gR) = hostAndJoin(a, b, "home")
    check(a.adopt(hR) && b.adopt(gR) && eventually { a.vault!!.ready && b.vault!!.ready }, "share: the real vault again ($hR / $gR)")
    a.vault!!.setInDecoy(a.entry(mail.id)!!, true)
    val realState = a.vault!!.sharedState()
    a.lock(); b.lock()
    val (hD, gD) = hostAndJoin(a, b, "not home")
    check(a.adopt(hD) && b.adopt(gD) && a.vault!!.isDecoy && eventually { a.vault!!.ready && a.entries().map { it.id } == listOf(mail.id) },
        "share: the decoy vault, showing the one login chosen for it ($hD / $gD)")
    check(a.vault!!.contents.shared == null && a.vault!!.sharedIds().isEmpty(), "share: the decoy has no sharing of the real vault's")
    check(a.vault!!.setShared(a.entry(mail.id)!!, true) && eventually { b.vault!!.sharedIds() == setOf(mail.id) }, "share: Share works inside the decoy, on its own state")
    val n = Device("Pixel N", net)
    val (hn, gn, askedN) = shareWith(a, n)
    val decoyOf2 = decoyOf(a)
    check(askedN == "Pixel N" && hn is Outcome.SharedWith && gn is Outcome.SharedBy && n.vaults.sharedVault()!!.contentEquals(decoyOf2), "share: a phone joins the decoy's sharing ($hn / $gn)")
    n.biometrics()
    check(n.quick.lookup("mail.example").map { it.password } == listOf("m41l") && run { n.biometrics(); n.quick.lookup("bank.com").isEmpty() },
        "share: and gets what the decoy shares")
    check(a.vault!!.sharedState().members.map { it.name } == listOf("Pixel N"), "share: the decoy's members are its own")
    a.lock(); b.lock()
    val (hR2, gR2) = hostAndJoin(a, b, "home")
    check(a.adopt(hR2) && b.adopt(gR2) && eventually { a.vault!!.ready } && !a.vault!!.isDecoy, "share: the real vault once more")
    val after = a.vault!!.sharedState()
    check(after.ids == realState.ids && after.all == realState.all && after.members.map { it.id } == realState.members.map { it.id } &&
        after.updatedAt == realState.updatedAt, "share: the decoy's sharing never touched the real vault's")

    // ---- the owner answers after the approval window; a lapsed approval is asked again ----
    val w = Device("Pixel W", net, windowMs = 2_000)
    w.staleApprovals = 1
    a.qrs.clear(); a.asked.clear()
    val hw = a.hostShare()
    val gw = w.shareScan(a.qrs.next())
    val askedW = a.asked.poll(10, TimeUnit.SECONDS)
    Thread.sleep(3_000) // longer than the guest key's 2 s window
    a.engine.answerShare(true)
    val hwo = hw.next(); val gwo = gw.next()
    check(askedW == "Pixel W" && hwo is Outcome.SharedWith && gwo is Outcome.SharedBy && w.vaults.isMember() && w.shareAsks == 2,
        "share: the owner answering after the guest's approval window still shares; a lapsed approval is asked again ($hwo / $gwo, asked ${w.shareAsks})")
    val wHost = a.vault!!.sharedIds().mapNotNull { a.entry(it) }.first { it.password.isNotEmpty() }
    w.biometrics()
    check(w.quick.lookup(wHost.host).any { it.password == wHost.password }, "share: and its quick store was built (${wHost.host})")

    // ---- a real member, for the vault-mark checks below ----
    val r = Device("Pixel R", net)
    val (hR0, gR0, askedR) = shareWith(a, r)
    check(askedR == "Pixel R" && hR0 is Outcome.SharedWith && gR0 is Outcome.SharedBy && r.vaults.sharedVault()!!.contentEquals(a.vault!!.vaultBytes) &&
        r.vaults.membership()!!.mark == docMark(a.vault!!.vaultBytes), "share: a phone joins the real vault's sharing; its membership holds the vault mark ($hR0 / $gR0)")
    a.lock(); b.lock()
    val (hD2, gD2) = hostAndJoin(a, b, "still not home")
    check(a.adopt(hD2) && b.adopt(gD2) && eventually { a.vault!!.ready && a.vault!!.sharedState().members.map { it.name } == listOf("Pixel N") },
        "share: after a real unlock the decoy keeps its own sharing ($hD2 / $gD2)")

    // ---- the vault mark: an owner in its decoy vault never removes a real member ----
    val rMember = r.vaults.membership()!!
    val rMain = r.store.shared!!
    r.store.addInbox(Vaults.inboxMark(rMain) + memberSave(rMain, "rsave.example", "r", "pr"))
    val rQuick = r.store.sharedQuick!!.copyOf()
    val rAsks = r.shareAsks
    val (hx, gx, askedX) = shareWith(a, r, answer = null)
    check(hx == Outcome.Failed("not a member") && gx == Outcome.NotShared && askedX == null && r.shareAsks == rAsks,
        "share: a real member scanning the owner in its decoy vault is denied, with no question on either side ($hx / $gx)")
    check(r.vaults.membership()!!.let { it.member == rMember.member && it.seq == rMember.seq && it.mark == rMember.mark } &&
        r.store.shared!!.contentEquals(rMain) && r.store.sharedQuick!!.contentEquals(rQuick) && r.store.inboxCount == 1 &&
        a.vault!!.sharedState().members.map { it.name } == listOf("Pixel N") && a.entries().none { it.host == "rsave.example" },
        "share: it keeps its membership, quick store and inbox; the decoy took nothing in")
    a.lock(); b.lock()
    val (hR3, gR3) = hostAndJoin(a, b, "home")
    check(a.adopt(hR3) && b.adopt(gR3) && eventually { a.vault!!.ready } && !a.vault!!.isDecoy, "share: the real vault again, for the update")
    Thread.sleep(1_100) // seq is in seconds
    val (hU2, gU2, askedU2) = shareWith(a, r, answer = null)
    check(hU2 is Outcome.SharedWith && gU2 is Outcome.SharedBy && gU2.updated && askedU2 == null && r.store.inboxCount == 0 &&
        r.vaults.membership()!!.seq > rMember.seq && eventually { a.entries().any { it.host == "rsave.example" } },
        "share: the same member then updates normally from the real vault; its save is taken in ($hU2 / $gU2)")
    val (hn2, gn2, askedN2) = shareWith(a, n, answer = null)
    check(hn2 == Outcome.Failed("not a member") && gn2 == Outcome.NotShared && askedN2 == null && n.vaults.isMember() && n.vaults.sharedVault()!!.contentEquals(decoyOf2),
        "share: a member of the decoy's sharing is denied by the real vault and keeps its membership ($hn2 / $gn2)")

    // ---- shared logins beside a vault of the phone's own ----
    val o = Device("Pixel O", net)
    o.store.main = decoyOf2 // a vault of its own, not the one shared
    o.biometrics()
    o.quick.saveLocked("mine.example", "me", "mine-pw")
    val (ho2, go2, askedO) = shareWith(a, o, answer = true)
    check(askedO == "Pixel O" && ho2 is Outcome.SharedWith && go2 is Outcome.SharedBy && o.vaults.isMember() &&
        o.vaults.mainVault()!!.contentEquals(decoyOf2) && o.vaults.sharedVault()!!.contentEquals(a.vault!!.vaultBytes),
        "share: a phone with a vault of its own joins; its own stays the main vault ($ho2 / $go2)")
    val sharedHost = a.entries().first { it.id in a.vault!!.sharedIds() && it.password.isNotEmpty() }.host
    o.biometrics()
    val oShared = o.quick.lookup(sharedHost)
    o.biometrics()
    val oMine = o.quick.lookup("mine.example")
    check(oShared.isNotEmpty() && oMine.map { it.password } == listOf("mine-pw"), "share: Get finds its own logins and the shared ones")
    val inboxBefore = o.store.inboxCount
    o.biometrics()
    o.quick.saveLocked("mine2.example", "me", "m2")
    check(o.store.inboxCount == inboxBefore + 1 && o.vaults.sharedSaves().isEmpty(), "share: Add goes to its own vault, not to the owner")
    // Get says which results are shared; Add can choose the shared logins; an Edit of a shared login goes to the owner.
    o.biometrics()
    val oFound = o.quick.find(sharedHost)
    o.biometrics()
    check(oFound.isNotEmpty() && oFound.all { it.shared } && o.quick.find("mine.example").none { it.shared },
        "share: Get marks the results that are shared")
    val sharedLogin = a.entries().first { it.host == sharedHost && it.id in a.vault!!.sharedIds() }
    val unshared = a.entries().first { it.id !in a.vault!!.sharedIds() && it.password.isNotEmpty() && it.file == null && siteKey(it.host) != null }
    o.biometrics()
    o.quick.saveLocked("toowner.example", "me", "t1", toShared = true)
    o.biometrics()
    o.quick.saveLocked(sharedHost, sharedLogin.username, "edited-by-o", editOf = sharedLogin.username, toShared = true)
    o.biometrics()
    // Not shared with it, so it can't see it; a save naming it anyway is dropped by the owner.
    o.quick.saveLocked(unshared.host, unshared.username, "sneaky", editOf = unshared.username, toShared = true)
    check(o.vaults.sharedSaves().size == 3 && o.store.inboxCount == inboxBefore + 4, "share: Save to shared and a shared Edit go to the owner, not its own vault")
    val pendingBefore = a.vault!!.contents.pending.size
    val (hO3, gO3, _) = shareWith(a, o, answer = null)
    check(hO3 is Outcome.SharedWith && gO3 is Outcome.SharedBy && o.vaults.sharedSaves().isEmpty() &&
        eventually { a.entries().any { it.host == "toowner.example" && it.id in a.vault!!.sharedIds() } },
        "share: the owner takes in the member's new login, shared at once ($hO3 / $gO3)")
    val pend = a.vault!!.contents.pending
    check(pend.size == pendingBefore + 1 && pend.any { it.host == sharedHost && it.password == "edited-by-o" && it.editOf == sharedLogin.username } &&
        pend.none { it.password == "sneaky" } && a.entries().first { it.id == unshared.id }.password == unshared.password,
        "share: the member's Edit of a shared login is a pending save; one naming a login not shared is dropped")
    a.vault!!.contents.pending.filter { it.password == "edited-by-o" }.forEach { a.vault!!.resolve(it, SaveResolution.Reject) }
    o.biometrics()
    val oSites = o.quick.sharedSites()
    check(oSites != null && sharedHost in oSites && "mine.example" !in oSites, "share: the unlocked vault lists the shared sites only (${oSites?.size} sites)")
    o.vaults.leave()
    o.biometrics()
    check(o.quick.lookup(sharedHost).isEmpty() && o.vaults.hasMain() && o.store.inboxCount == inboxBefore + 1,
        "share: Leave removes the shared logins and keeps its own vault and saves")
    // An earlier version kept a member's files in place of the main vault's.
    val e = Device("Pixel E", net)
    e.store.main = n.store.shared; e.store.quick = n.store.sharedQuick; e.store.membership = n.store.membership
    e.vaults.moveMembershipAside()
    check(e.store.main == null && e.store.quick == null && e.store.shared!!.contentEquals(n.store.shared!!) &&
        e.store.sharedQuick != null && e.vaults.isMember() && !e.vaults.hasMain(), "share: an earlier member's files move beside the main vault")
    a.lock(); b.lock()
}

/** A public key that only stands in for a Mac account's device key. */
fun m0Key(): ByteArray = WindowKey(1).publicKey

/** The decoy vault's bytes of the vault unlocked on [d] (the decoy itself here). */
fun decoyOf(d: Device): ByteArray = d.vault!!.vaultBytes

// ------------------------------------------------------------ automatic sync

/**
 * Automatic sync (APP-PROTOCOL.md "Automatic sync"). Discovery is the
 * engine's own SyncAdvertiser / SyncBrowser, fed by [LocalNet] over loopback
 * instead of DNS-SD; every connection, offer, handshake and message is real.
 */
fun autoSyncTest(net: LocalNet) {
    val hub = TestHub("Auto Mac")
    net.fixed += HubCandidate(hub.name, hub.address)
    val a = Device("Auto A", net)
    val b = Device("Auto B", net)
    val c = Device("Auto C", net)
    val (sA, sB) = setupVault(hub, a, b, "auto")
    // The phones replace the Mac: three engine devices, C is device 1.
    val (hH, hS, hN) = phoneAddDevice(a, b, c, "auto")
    check(sA == Outcome.SetupDone(2) && sB == Outcome.SetupDone(3) && hH == Outcome.AddedDevice(1) && hS == Outcome.Added && hN == Outcome.AddedHere(1),
        "auto: a vault on three phones, C as device 1 ($hH / $hS / $hN)")
    val rosters = listOf(a, b, c).map { it.vaults.mainRoster() }
    check(rosters.all { r -> r != null && r.roster.keys == setOf(1, 2, 3) && r.roster.getValue(1).contentEquals(c.identity.publicKey()) &&
        r.roster.getValue(2).contentEquals(a.identity.publicKey()) && r.roster.getValue(3).contentEquals(b.identity.publicKey()) } &&
        Json.parseObject(String(a.store.mainRoster!!)).keys == setOf("v", "roster", "seq"),
        "auto: each phone keeps its main vault's roster (public keys) beside the main vault, written when the vault is saved")

    // ---- a third locked phone: its inbox reaches the vault, a device package comes back ----
    c.biometrics()
    c.quick.saveLocked("locked.example", "c", "l0cked")
    check(c.store.inboxCount == 1, "auto: C has one locked save in its inbox")
    check(c.vaults.unsyncedCount() == 1 && c.store.noteCount == 1, "auto: it is one unsynced change, with its note")
    val (h0, g0) = hostAndJoin(a, b, "auto")
    check(a.adopt(h0) && b.adopt(g0) && eventually { a.vault!!.ready && b.vault!!.ready }, "auto: A and B unlock with each other ($h0 / $g0)")
    val kept = a.vault!!.add("kept.example", "k", "k33p", "")
    check(eventually { b.entry(kept.id) != null }, "auto: their QR link syncs")
    listOf(a, b, c).forEach { it.auto.start() }
    check(eventually { a.auto.instance != null && b.auto.instance != null && c.auto.instance == null } &&
        a.auto.instance!!.matches(Regex("[0-9a-f]{16}")) && net.autoAds.size == 2,
        "auto: the two unlocked phones advertise auto=1 under a random 16-hex name; the locked one does not")
    check(eventually { c.store.devicePackage != null && c.store.inboxCount == 0 && c.deviceSynced > 0 },
        "auto: the locked phone got a device package and its inbox items were taken (${c.deviceSynced} syncs)")
    check(c.vaults.unsyncedCount() == 0 && c.store.noteCount == 0, "auto: the hand-over took the notes too: nothing is unsynced")
    check(eventually { a.entries().any { it.host == "locked.example" && it.password == "l0cked" } && b.entries().any { it.host == "locked.example" } },
        "auto: its locked save joined the vault on both unlocked phones")
    check(a.liveAutoLinks().isEmpty() && b.liveAutoLinks().isEmpty(), "auto: the QR link between A and B stays the only link between them")
    check(eventually { a.vault!!.contents.devices.any { it.id.toInt() == 1 && it.syncedAt > 0u } },
        "auto: the host recorded device 1's sync (Settings' device sync times)")
    val added = a.vault!!.add("added.example", "n", "n3w", "")
    Thread.sleep(1_100) // the package seq is in seconds
    val before = c.store.devicePackage
    val added2 = a.vault!!.edit(a.entry(added.id)!!, "added.example", "n", "n3wer", "", true)
    check(eventually { c.store.devicePackage != null && !c.store.devicePackage!!.contentEquals(before) },
        "auto: a change on the unlocked pair sends the locked phone a new package while connected")
    settled { c.store.devicePackage } // both unlocked phones send one
    c.biometrics()
    val got = c.quick.lookup("added.example")
    check(got.map { it.password } == listOf(added2.password) && c.store.devicePackage == null && c.vaults.deviceSeq() > 0,
        "auto: C's next Get opens the package, rebuilds the quick store before the lookup and deletes it (${got.map { it.password }}, waiting ${c.store.devicePackage != null}, seq ${c.vaults.deviceSeq()})")
    c.biometrics()
    check(c.quick.lookup("locked.example").map { it.password } == listOf("l0cked") && run { c.biometrics(); c.quick.lookup("kept.example").size == 1 },
        "auto: and finds everything the vault holds, its own locked save included")
    // An older package (seq not above the last used) is deleted unopened.
    // C stops syncing meanwhile, so a real new package cannot replace the planted one.
    c.auto.stop()
    val stale = sealDevicePackage(c.key.publicKey, DevicePackage(vaultMark(c.store.main!!), 5u, emptyList()))
    c.store.devicePackage = stale
    c.biometrics()
    check(c.quick.lookup("kept.example").size == 1 && c.store.devicePackage == null, "auto: a package not newer than the last one used is dropped, the store kept")
    val alien = sealDevicePackage(c.key.publicKey, DevicePackage("0123456789abcdef", (nowSeconds() + 100).toULong(), emptyList()))
    c.store.devicePackage = alien
    c.biometrics()
    check(c.quick.lookup("kept.example").size == 1 && c.store.devicePackage == null, "auto: a package for another vault's mark is dropped, the store kept")
    c.auto.start()

    // ---- two unlocked devices auto-link (the lower id connects) ----
    a.link!!.bye()
    check(eventually { a.link?.linked == false && b.link?.linked == false }, "auto: A and B leave their QR link, both still unlocked")
    a.auto.setUnlocked(a.vault, null); b.auto.setUnlocked(b.vault, null)
    check(eventually { a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1 },
        "auto: the two unlocked phones link by themselves (${a.liveAutoLinks().size} / ${b.liveAutoLinks().size})")
    Thread.sleep(800) // longer than the higher id's wait
    check(a.liveAutoLinks().size == 1 && b.liveAutoLinks().size == 1 && a.liveAutoLinks()[0].peerId == 3 && b.liveAutoLinks()[0].peerId == 2,
        "auto: exactly one link between them, not two")
    val viaAuto = b.vault!!.add("auto-linked.example", "x", "x1", "")
    check(eventually { a.entry(viaAuto.id) != null } && eventually { a.liveAutoLinks()[0].syncedAtMs > 0 },
        "auto: the automatic link syncs like an unlock's link (Synced <time>)")
    check(eventually { c.deviceSynced > 0 && c.store.devicePackage != null }, "auto: the locked phone reconnected to the new hosts")

    // ---- a member gets updates without scanning, and its save reaches the owner ----
    val m = Device("Auto M", net, windowMs = 14_000)
    a.vault!!.setShared(a.entry(kept.id)!!, true)
    val (hm, gm, askedM) = shareWith(a, m)
    check(askedM == "Auto M" && hm is Outcome.SharedWith && gm is Outcome.SharedBy && m.vaults.isMember(), "auto: M joins by the share QR once ($hm / $gm)")
    m.auto.start()
    check(eventually { m.memberUpdated >= 2 }, "auto: M connects to both owner phones by itself and is updated (${m.memberUpdated})")
    val updates = m.memberUpdated
    a.vault!!.setShared(a.entry(added.id)!!, true)
    check(eventually { m.memberUpdated > updates && m.store.waitingShare != null }, "auto: a change to what is shared reaches M while connected, stored sealed")
    settled { m.store.waitingShare } // both owner phones send one
    // A device that has not yet synced the change sends later, with a later seq but older content: it must not replace it.
    val waitingNow = m.store.waitingShare
    val held = WaitingShare.from(waitingNow)!!
    check(held.version > 0 && !m.vaults.storeWaitingShare(byteArrayOf(1, 2, 3), held.version - 1, nowSeconds() + 1000) &&
        m.store.waitingShare.contentEquals(waitingNow),
        "auto: a later package with older content (lower version) does not replace the waiting one (version ${held.version})")
    check(!m.vaults.storeWaitingShare(byteArrayOf(1, 2, 3), held.version, held.seq) && m.store.waitingShare.contentEquals(waitingNow),
        "auto: nor does one of the same version and seq")
    m.biometrics()
    val gotM = m.quick.lookup("added.example").map { it.password }
    check(gotM == listOf(added2.password) && m.store.waitingShare == null,
        "auto: M's next Get opens the waiting package first and finds the newly shared login ($gotM, waiting ${m.store.waitingShare != null})")
    val memberId = m.vaults.membership()!!.member
    check(eventually { a.vault!!.sharedState().members.first { it.id == memberId }.let { it.lastSeen > 0u && it.synced == a.vault!!.currentSharedDigest() } },
        "auto: the owner records Last connected and Up to date, as for a scan")
    m.biometrics()
    m.quick.saveLocked("member.example", "mm", "m3mber")
    check(m.vaults.unsyncedCount() == 1 && m.store.noteCount == 1, "auto: the member's save is its one unsynced change")
    m.auto.stop(); m.auto.start() // the next appearance delivers it
    check(eventually { a.entries().any { it.host == "member.example" } && m.store.inboxCount == 0 },
        "auto: M's locked save reaches the owner with no scan, and leaves M's inbox")
    check(m.vaults.unsyncedCount() == 0 && m.store.noteCount == 0, "auto: delivered by itself, its note went with it")
    check(m.approvals == 3, "auto: M was never asked for anything by automatic sync (${m.approvals} approvals, all its own Gets and Adds)")

    // ---- a guest the host turns away during a QR session tries again ----
    m.biometrics()
    m.quick.saveLocked("retry.example", "r", "r3try")
    // A hosts a QR session; so, for the test, do the other hosts: automatic guests are closed before the offer.
    listOf(a, b, c).forEach { it.auto.paused = true }
    m.auto.stop(); m.auto.start()
    Thread.sleep(800)
    check(m.store.inboxCount == 1, "auto: while A shows a QR, M is turned away and keeps its save")
    listOf(a, b, c).forEach { it.auto.paused = false }
    check(eventually { a.entries().any { it.host == "retry.example" } && m.store.inboxCount == 0 },
        "auto: M tries again once A's QR session ends, with no new appearance, and its save arrives")

    // ---- a stranger (unpinned) is refused ----
    val s = Device("Stranger", net)
    s.store.main = c.store.main
    s.store.mainRoster = MainRoster(mapOf(1 to SoftwareIdentity().publicKey(), 2 to a.identity.publicKey(), 3 to s.identity.publicKey())).toBytes()
    val devicesBefore = a.vault!!.contents.devices.size
    s.auto.start()
    Thread.sleep(1_000)
    check(s.store.devicePackage == null && s.deviceSynced == 0 && a.vault!!.contents.devices.size == devicesBefore,
        "auto: a device not in the vault's roster is refused at the handshake")
    s.auto.stop()

    // ---- a QR unlock still works while automatic sync runs ----
    a.lock()
    check(eventually { b.liveAutoLinks().isEmpty() }, "auto: A locks; its automatic link ends")
    check(eventually { a.deviceSynced > 0 }, "auto: A, now locked, syncs with B as a locked device")
    c.auto.paused = true // C hosts a QR session: it comes first
    c.qrs.clear()
    val hq2 = c.host("auto")
    val qr2 = c.qrs.next()
    val gq2 = a.scan(qr2)
    val hq2o = hq2.next(); val gq2o = gq2.next()
    c.auto.paused = false
    check(net.autoAds.isNotEmpty() && c.adopt(hq2o) && a.adopt(gq2o) && eventually { a.entry(viaAuto.id) != null && c.entry(viaAuto.id) != null },
        "auto: a QR unlock works while automatic hosts are on the network (the guest gets past them) ($hq2o / $gq2o)")

    // ---- an owner in its decoy vault answers sync_none; the device and the member keep everything ----
    listOf(a, b, c).forEach { it.lock() }
    check(eventually { net.autoAds.isEmpty() }, "auto: nothing advertises once every phone is locked")
    c.biometrics()
    c.quick.saveLocked("waits.example", "w", "w8")
    val cPackage = c.store.devicePackage
    val cQuick = c.store.quick!!.copyOf()
    val cSynced = c.deviceSynced
    val mMember = m.vaults.membership()!!
    val mQuick = m.store.sharedQuick!!.copyOf()
    val mUpdated = m.memberUpdated
    val (hd, gd) = hostAndJoin(a, b, "not auto")
    check(a.adopt(hd) && b.adopt(gd) && a.vault!!.isDecoy && eventually { a.vault!!.ready }, "auto: A and B open the decoy vault ($hd / $gd)")
    check(eventually { net.autoAds.size == 2 }, "auto: the decoy vault advertises like any vault")
    Thread.sleep(1_500)
    check(c.store.inboxCount == 1 && c.deviceSynced == cSynced && c.store.devicePackage.contentEquals(cPackage) && c.store.quick!!.contentEquals(cQuick) &&
        a.entries().none { it.host == "waits.example" },
        "auto: the locked phone gets sync_none from the decoy: nothing taken, nothing stored, nothing shown")
    check(m.vaults.membership()!!.let { it.member == mMember.member && it.seq == mMember.seq } && m.store.sharedQuick!!.contentEquals(mQuick) &&
        m.memberUpdated == mUpdated && m.vaults.isMember(), "auto: the real vault's member keeps everything too")
    a.lock(); b.lock()

    // ---- a removed member gets share_removed ----
    val (hr, gr) = hostAndJoin(a, b, "auto")
    check(a.adopt(hr) && b.adopt(gr) && eventually { a.vault!!.ready && b.vault!!.ready }, "auto: the real vault again ($hr / $gr)")
    check(eventually { c.store.inboxCount == 0 && a.entries().any { it.host == "waits.example" } }, "auto: and now the locked phone's save is taken")
    check(eventually { m.memberUpdated > mUpdated }, "auto: and the member is updated again")
    a.vault!!.removeMember(memberId)
    check(eventually { !m.vaults.isMember() && m.noLongerShared > 0 && m.store.waitingShare == null && m.store.sharedQuick == null },
        "auto: a member removed while connected is told share_removed and leaves")
    m.biometrics()
    check(m.quick.lookup("kept.example").isEmpty(), "auto: and Get finds nothing after leaving")

    listOf(a, b, c, m, s).forEach { it.auto.stop() }
    a.lock(); b.lock()
    check(eventually { net.autoAds.isEmpty() }, "auto: in the background nothing advertises")
}

// ---------------------------------------------------------------- photos

/** One JPEG segment: marker, length, body. */
fun segment(marker: Int, body: ByteArray): ByteArray {
    val len = body.size + 2
    return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + body
}

/** A little-endian TIFF (EXIF) with a camera make and a GPS latitude, as a phone writes it. */
fun exifWithGps(): ByteArray {
    val b = java.nio.ByteBuffer.allocate(104).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    b.put("II".toByteArray()); b.putShort(42); b.putInt(8)
    // IFD0 at 8: Make, GPSInfo.
    b.putShort(2)
    b.putShort(0x010F); b.putShort(2); b.putInt(12); b.putInt(68)
    b.putShort(0x8825.toShort()); b.putShort(4); b.putInt(1); b.putInt(38)
    b.putInt(0)
    // GPS IFD at 38: GPSLatitudeRef "N", GPSLatitude 51/1 30/1 2/1.
    b.putShort(2)
    b.putShort(1); b.putShort(2); b.putInt(2); b.put("N".toByteArray()); b.put(0); b.putShort(0)
    b.putShort(2); b.putShort(5); b.putInt(3); b.putInt(80)
    b.putInt(0)
    b.put("TestMakeCam".toByteArray()); b.put(0)
    for (v in listOf(51, 30, 2)) { b.putInt(v); b.putInt(1) }
    return "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + b.array()
}

/**
 * Photos (APP-UI.md "Photos"): PhotoClean.strip, the step every photo goes
 * through last before it is sealed, fed a photo with GPS EXIF. The app's
 * decode and re-encode (PhotoPrep, android.graphics) cannot run here.
 */
fun photoTests() {
    // A plain JPEG (JFIF only), then the same with EXIF + GPS, XMP, IPTC, MPF, an ICC profile and a comment.
    val img = java.awt.image.BufferedImage(64, 48, java.awt.image.BufferedImage.TYPE_INT_RGB)
    img.createGraphics().apply { color = java.awt.Color.RED; fillRect(0, 0, 32, 48); color = java.awt.Color.BLUE; fillRect(32, 0, 32, 48); dispose() }
    val plainOut = java.io.ByteArrayOutputStream()
    javax.imageio.ImageIO.write(img, "jpg", plainOut)
    val plain = plainOut.toByteArray()
    check(PhotoClean.metadata(plain).isEmpty(), "photo: a re-encoded JPEG has no metadata segment")
    // Inserted after SOI and APP0, where a camera puts them.
    val app0End = 2 + 2 + (((plain[4].toInt() and 0xFF) shl 8) or (plain[5].toInt() and 0xFF))
    val icc = segment(0xE2, "ICC_PROFILE\u0000\u0001\u0001profile".toByteArray(Charsets.ISO_8859_1))
    val tagged = plain.copyOfRange(0, app0End) +
        segment(0xE1, exifWithGps()) +
        segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta><exif:GPSLatitude>51,30N</exif:GPSLatitude></x:xmpmeta>".toByteArray(Charsets.ISO_8859_1)) +
        segment(0xED, "Photoshop 3.0\u0000IPTC city TestCity".toByteArray(Charsets.ISO_8859_1)) +
        segment(0xE2, "MPF\u0000second picture".toByteArray(Charsets.ISO_8859_1)) +
        icc +
        segment(0xFE, "secret comment".toByteArray()) +
        plain.copyOfRange(app0End, plain.size)
    val found = PhotoClean.metadata(tagged)
    check(found.any { it.startsWith("APP1 Exif") } && found.any { it.startsWith("APP1 http") } && "COM" in found &&
        javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(tagged)) != null,
        "photo: the test photo carries EXIF with GPS, XMP, IPTC and a comment and still decodes: $found")
    val clean = PhotoClean.strip(tagged)
    val text = String(clean, Charsets.ISO_8859_1)
    check(PhotoClean.metadata(clean).isEmpty(), "photo: after strip no metadata segment is left")
    check(listOf("Exif", "TestMakeCam", "xmpmeta", "GPS", "TestCity", "secret comment", "MPF").none { it in text },
        "photo: no trace of the location, camera, XMP, IPTC or comment in the bytes")
    check("ICC_PROFILE" in text, "photo: the colour profile is kept")
    val decoded = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(clean))
    check(decoded != null && decoded.width == 64 && decoded.height == 48, "photo: the stripped photo decodes at the same size")
    check(clean.contentEquals(plain.copyOfRange(0, app0End) + icc + plain.copyOfRange(app0End, plain.size)),
        "photo: the image data is kept byte for byte")
    check(PhotoClean.strip(clean).contentEquals(clean), "photo: stripping twice changes nothing")
    check(runCatching { PhotoClean.strip("not a photo".toByteArray()) }.isFailure &&
        runCatching { PhotoClean.strip(tagged.copyOfRange(0, 30)) }.isFailure,
        "photo: something that is not a whole JPEG is refused")
    check(PhotoClean.targetSide(6000, 3000) == 4096 && PhotoClean.targetSide(4032, 3024) == 4032 && PhotoClean.targetSide(300, 4500) == 4096,
        "photo: very large photos are scaled to 4096 px on the longest side; a 12 MP photo keeps its size")
    check(PhotoClean.name(0, 0).startsWith("Photo ") && PhotoClean.name(0, 0).endsWith(".jpg") && PhotoClean.name(0, 2).endsWith("-3.jpg") &&
        previewOf(FileRef("x", PhotoClean.name(0), PhotoClean.MIME, 1u, "0".repeat(64), "k")) == Preview.IMAGE,
        "photo: named \"Photo <date time>.jpg\" (\"-2\", \"-3\" for later ones of a pick) and shown as an image")
}

/** RFC 4180, as other password managers read the exported CSV. */
fun parseCsv(text: String): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (quoted) {
            if (c == '"') { if (i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ } else quoted = false }
            else field.append(c)
        } else when (c) {
            '"' -> quoted = true
            ',' -> { row.add(field.toString()); field.clear() }
            '\r' -> {}
            '\n' -> { row.add(field.toString()); field.clear(); rows.add(row); row = mutableListOf() }
            else -> field.append(c)
        }
        i++
    }
    return rows
}

/** Export (SPEC.md 6.17, APP-UI.md "Settings"): the encrypted backup, restore, refusals, the decoy, the CSV. */
fun backupTest(net: LocalNet) {
    val hub = TestHub("Backup Mac")
    net.fixed += HubCandidate(hub.name, hub.address)
    val a = Device("Backup A", net)
    val b = Device("Backup B", net)
    val (sA, sB) = setupVault(hub, a, b, "safe")
    val (h0, g0) = hostAndJoin(a, b, "safe")
    check(sA == Outcome.SetupDone(2) && sB == Outcome.SetupDone(3) && a.adopt(h0) && b.adopt(g0), "backup: a vault on two phones, unlocked")
    val keep = a.vault!!.add("keep.example", "k", "keep-old-secret", "")
    val gone = a.vault!!.add("gone.example", "g", "gone-secret", "")
    val doc = "backup me: contract text".toByteArray()
    val file = a.vault!!.addFile("Contract", "contract.txt", "text/plain", doc, "")
    val blobId = file.file!!.blob
    check(eventually { b.entry(file.id) != null && b.store.blobs.containsKey(blobId) && same(a.entries(), b.entries()) },
        "backup: two logins and a file on both phones")

    val full = java.io.ByteArrayOutputStream().also { out ->
        val made = a.vault!!.writeBackup(out, true)
        check(made.files == 1 && made.missing == 0, "backup: it holds the file")
    }.toByteArray()
    check(full.copyOf(8).contentEquals("VULTIBAK".toByteArray()), "backup: the file starts with its magic (${full.size} bytes)")
    check(a.vault!!.backupFiles() == (1 to doc.size.toLong()), "backup: Include files counts 1 file of ${doc.size} bytes")
    val asText = String(full, Charsets.ISO_8859_1)
    check(listOf("keep.example", "keep-old-secret", "gone-secret", "contract", "Contract").none { asText.contains(it) },
        "backup: no site, password or file name is readable in it")

    // After the backup: one login edited, one deleted, one added.
    a.vault!!.edit(a.entry(keep.id)!!, "keep.example", "k", "keep-new", "", true)
    a.vault!!.delete(a.entry(gone.id)!!)
    a.vault!!.add("after.example", "a", "after-pw", "")
    check(eventually { same(a.entries(), b.entries()) && b.entry(gone.id) == null }, "backup: the changes sync")
    val before = b.entries()
    val r = b.vault!!.restoreBackup(java.io.ByteArrayInputStream(full))
    check(r.added == 0 && r.files == 0 && r.withFiles && same(b.entries(), before), "restore: after newer changes it adds nothing ($r)")
    check(b.entry(keep.id)?.password == "keep-new" && b.entry(gone.id) == null, "restore: the edit keeps its new password, the deleted login stays gone")
    check(eventually { same(a.entries(), b.entries()) && a.vault!!.summary().contentEquals(b.vault!!.summary()) }, "restore: the phones stay in step")
    check(BackupText.restored(r).endsWith("nothing was missing."), "restore: Settings says nothing was missing")

    // The blob is lost on both phones: the backup brings it back.
    a.store.blobs.remove(blobId); b.store.blobs.remove(blobId)
    val r2 = b.vault!!.restoreBackup(java.io.ByteArrayInputStream(full))
    check(r2.files == 1 && b.store.blobs.containsKey(blobId) && b.vault!!.readFile(b.entry(file.id)!!)!!.contentEquals(doc),
        "restore: a lost file comes back and opens to the same bytes")

    // Files left out.
    // Phone A still lacks the blob: a backup made there says the file is not on it.
    val fromA = java.io.ByteArrayOutputStream().let { a.vault!!.writeBackup(it, true) }
    check(fromA.files == 0 && fromA.missing == 1, "backup: a file not on this phone is counted as missing, not written")
    val lean = java.io.ByteArrayOutputStream().also { b.vault!!.writeBackup(it, false) }.toByteArray()
    val now = java.io.ByteArrayOutputStream().also { b.vault!!.writeBackup(it, true) }.toByteArray()
    val rl = a.vault!!.restoreBackup(java.io.ByteArrayInputStream(lean))
    check(lean.size < now.size - doc.size && !rl.withFiles && rl.files == 0 && BackupText.restored(rl).endsWith("This backup has no files."),
        "backup: without files it is smaller (${lean.size} < ${now.size}) and says so when restored ($rl)")

    // Refused, with nothing changed.
    val summary = b.vault!!.summary()
    fun refused(bytes: ByteArray): String = try {
        b.vault!!.restoreBackup(java.io.ByteArrayInputStream(bytes)); "restored"
    } catch (e: Exception) { BackupText.describe(e) }
    val changed = full.copyOf().also { it[40] = (it[40].toInt() xor 1).toByte() }
    check(refused(changed) == "This backup is from another vault, or it was changed.", "restore: a changed byte in the header is refused")
    check(refused("Title,URL,Username,Password\r\nx,https://x.com,u,p\r\n".toByteArray()) == BackupText.NOT_BACKUP &&
        refused(full.copyOf(10)) == BackupText.NOT_BACKUP, "restore: a CSV or a stub is not a backup")
    check(refused(full.copyOf(full.size - 3)) == BackupText.CUT_SHORT, "restore: a backup cut short says its files are damaged")
    check(b.vault!!.summary().contentEquals(summary), "restore: a refused file changes nothing")
    val head = full.copyOf(16 + backupHeaderLength(full.copyOf(16)).toInt())
    val other = TestHub("Other Mac")
    net.fixed += HubCandidate(other.name, other.address)
    setupVault(other, Device("Other A", net), Device("Other B", net), "other")
    check(throws<VultiException.Other> { other.unlocked.openBackup(other.vault, head) } &&
        throws<VultiException.Other> { other.unlocked.openBackup(hub.vault, head) },
        "restore: another vault's session cannot open it, even naming this vault")
    check(hub.unlocked.openBackup(hub.vault, head).log.count() > 0u, "restore: the vault's third device (the Mac) opens it")
    a.lock(); b.lock()

    // The decoy vault: the same format; only its own backups open in it.
    val (hD, gD) = hostAndJoin(a, b, "not safe")
    check(a.adopt(hD) && b.adopt(gD) && a.vault!!.isDecoy && eventually { a.vault!!.ready && b.vault!!.ready }, "backup: the decoy vault unlocks")
    val decoyFile = java.io.ByteArrayOutputStream().also { a.vault!!.writeBackup(it, true) }.toByteArray()
    check(decoyFile.copyOf(12).contentEquals(full.copyOf(12)), "backup: a decoy backup has the same preamble as a real one")
    check(b.vault!!.restoreBackup(java.io.ByteArrayInputStream(decoyFile)).added == 0, "restore: the decoy restores its own backup")
    check(refused(full) == "This backup is from another vault, or it was changed.", "restore: the real vault's backup does not open in the decoy")
    a.lock(); b.lock()

    // CSV: every login, with commas, quotes and line breaks, reads back field for field.
    val (h1, g1) = hostAndJoin(a, b, "safe")
    check(a.adopt(h1) && b.adopt(g1) && eventually { a.vault!!.ready }, "csv: the vault unlocks again")
    val code = parseOtpauth("otpauth://totp/Acme%20%26%20Co:me%40x.com?secret=GEZDGNBVGY3TQOJQ&issuer=Acme%20%26%20Co")
    val awkward = a.vault!!.add("comma.example", "a,b", "p\"w,\"x\" y", "line 1\nline 2, \"quoted\"", totp = code)
    a.vault!!.add("spaces.example", "s", "  spaced  ", "")
    a.vault!!.add("crlf.example", "c", "multi\nline", "a\r\nb")
    a.vault!!.add("", "", "", "a note alone", quick = false)
    val rows = parseCsv(String(a.vault!!.loginsCsv(), Charsets.UTF_8))
    check(rows.first() == listOf("Title", "URL", "Username", "Password", "Notes", "OTPAuth"), "csv: Safari's columns")
    val logins = a.entries().filter { it.file == null && (it.host.isNotEmpty() || it.password.isNotEmpty()) }
    val back = rows.drop(1).map { listOf(it[1].removePrefix("https://"), it[2], it[3], it[4]) }.toSet()
    check(back == logins.map { listOf(it.host, it.username, it.password, it.notes) }.toSet() && rows.size == logins.size + 1,
        "csv: every login reads back unchanged (${rows.size - 1})")
    val row = rows.first { it[0] == "comma.example" }
    val t = parseOtpauth(row[5])
    check(t.secret == "GEZDGNBVGY3TQOJQ" && t.issuer == "Acme & Co" && t.account == "me@x.com" &&
        totpCode(t, 59u).code == totpCode(awkward.totp!!, 59u).code, "csv: the one-time code reads back as the same code")
    check(rows.none { r -> r.any { it == "a note alone" } }, "csv: a note alone is not exported")

    // The login page (SPEC.md 6.20): in the vault, through an edit, in the CSV; never in the quick store.
    check(normalizeLoginUrl("https://u:p@Accounts.Page.example/signin?next=1#top", "page.example") == "https://accounts.page.example/signin" &&
        normalizeLoginUrl("https://page.example/", "page.example") == null && normalizeLoginUrl("ftp://page.example/x", "page.example") == null &&
        normalizeLoginUrl("javascript:alert(1)", "page.example") == null,
        "login page: scheme, host and path only; https or http only; the site alone is nothing")
    val paged = a.vault!!.add("page.example", "p", "page-pw", "", loginUrl = normalizeLoginUrl("https://accounts.page.example/signin?x=1", "page.example"))
    val pagedEdit = a.vault!!.edit(a.vault!!.entry(paged.id)!!, "page.example", "p", "page-pw2", "", true)
    check(pagedEdit.loginUrl == "https://accounts.page.example/signin" && a.entry(paged.id)?.loginUrl == pagedEdit.loginUrl &&
        eventually { b.entry(paged.id)?.let { it.password == "page-pw2" && it.loginUrl == pagedEdit.loginUrl } == true },
        "login page: it round trips through the vault, an edit that does not touch it keeps it, and it syncs")
    check(parseCsv(String(a.vault!!.loginsCsv(), Charsets.UTF_8)).first { it[0] == "page.example" }[1] == "https://accounts.page.example/signin",
        "login page: the CSV's URL column")
    check(openSiteUrl("page.example", pagedEdit.loginUrl) == "https://accounts.page.example/signin" &&
        openSiteUrl("page.example", null) == "https://page.example/" && openSiteUrl("page.example", "javascript:alert(1)") == "https://page.example/",
        "login page: Open site opens it, or https://<site>/ without one")
    a.biometrics()
    a.quick.noteEntries(a.vault!!.vaultBytes, a.entries()); a.quick.rebuildIfApproved()
    a.biometrics()
    val pageGot = a.quick.find("page.example")
    check(pageGot.map { it.site to it.password } == listOf("page.example" to "page-pw2") &&
        "signin" !in String(a.store.quick!!, Charsets.ISO_8859_1),
        "login page: Get returns the site, username and password; the quick store is built without it")
    check(a.vault!!.edit(a.vault!!.entry(paged.id)!!, "page.example", "p", "page-pw2", "", true, loginUrl = null).loginUrl == null,
        "login page: an edit can remove it")
    check(sharedAddress("https://shop.example/login?x=1") == "https://shop.example/login?x=1" &&
        sharedAddress("Sign in - Shop\nhttps://shop.example/login") == "https://shop.example/login" &&
        sharedAddress("just some text") == null && sharedAddress("ftp://shop.example/x") == null && sharedAddress("https:// shop.example") == null,
        "share: the web address in shared text, or none")
    a.lock(); b.lock()
}

// ------------------------------------------------------------- emergency key

/**
 * Settings, Export emergency key on [host]: [g1] scans the first code, [g2]
 * the second. Returns the three outcomes.
 */
fun phoneExport(host: Device, g1: Device, g2: Device, vaultName: String, passphrase: String?): Triple<Outcome, Outcome, Outcome> {
    host.emergencyQrs.clear()
    val outH = host.async { host.biometrics(); it.exportEmergencyKey(host.vaults.locate(vaultName), passphrase) }
    val (step1, qr1) = host.emergencyQrs.next()
    val out1 = g1.scan(qr1)
    if (step1 != 1) error("emergency codes out of order")
    val (step2, qr2) = host.emergencyQrs.next()
    if (step2 != 2) error("emergency codes out of order")
    val out2 = g2.scan(qr2)
    return Triple(outH.next(), out1.next(), out2.next())
}

/** "Opening with the emergency key" on [d]: open the key, one approval, the name, then unlock here alone. */
fun recoverOn(d: Device, qr: String, passphrase: String, vaultName: String = "main"): Outcome.Recovered {
    val key = Emergency.open(qr, passphrase)
    d.biometrics()
    val at = d.vaults.locate(vaultName)
    return try { Emergency.recover(d.vaults, at, key) } catch (e: Throwable) { at.close(); throw e }
}

/** "Choose image" on [d]: the picture file decoded to RGBA (javax.imageio here; the app uses android.graphics), no passphrase. */
fun recoverFromPicture(d: Device, file: ByteArray, vaultName: String = "main"): Outcome.Recovered {
    val img = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(file)) ?: throw NoKeyInPictureException()
    val (w, h) = img.width to img.height
    val rgba = ByteArray(w * h * 4)
    for (y in 0 until h) for (x in 0 until w) {
        val p = img.getRGB(x, y)
        val i = (y * w + x) * 4
        rgba[i] = (p shr 16).toByte(); rgba[i + 1] = (p shr 8).toByte(); rgba[i + 2] = p.toByte(); rgba[i + 3] = -1
    }
    val key = Emergency.openPicture(rgba, w, h)
    d.biometrics()
    val at = d.vaults.locate(vaultName)
    return try { Emergency.recover(d.vaults, at, key) } catch (e: Throwable) { at.close(); throw e }
}

/** RGBA from the core as an image of [w] x [h], scaled by [scale]. */
fun pictureImage(rgba: ByteArray, size: Int, scale: Double = 1.0): java.awt.image.BufferedImage {
    val img = java.awt.image.BufferedImage(size, size, java.awt.image.BufferedImage.TYPE_INT_RGB)
    for (y in 0 until size) for (x in 0 until size) {
        val i = (y * size + x) * 4
        img.setRGB(x, y, (rgba[i].toInt() and 255 shl 16) or (rgba[i + 1].toInt() and 255 shl 8) or (rgba[i + 2].toInt() and 255))
    }
    if (scale == 1.0) return img
    val n = (size * scale).toInt()
    val out = java.awt.image.BufferedImage(n, n, java.awt.image.BufferedImage.TYPE_INT_RGB)
    val g = out.createGraphics()
    g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR)
    g.drawImage(img, 0, 0, n, n, null)
    g.dispose()
    return out
}

fun pngOf(img: java.awt.image.BufferedImage): ByteArray =
    java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()

fun jpegOf(img: java.awt.image.BufferedImage, quality: Float): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val writer = javax.imageio.ImageIO.getImageWritersByFormatName("jpeg").next()
    val param = writer.defaultWriteParam.apply {
        compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
        compressionQuality = quality
    }
    javax.imageio.ImageIO.createImageOutputStream(out).use { ios ->
        writer.output = ios
        writer.write(null, javax.imageio.IIOImage(img, null, null), param)
    }
    writer.dispose()
    return out.toByteArray()
}

/** The chunk types of a PNG file. */
fun pngChunks(png: ByteArray): List<String> {
    val out = mutableListOf<String>()
    var i = 8
    while (i + 8 <= png.size) {
        val len = ((png[i].toInt() and 255) shl 24) or ((png[i + 1].toInt() and 255) shl 16) or ((png[i + 2].toInt() and 255) shl 8) or (png[i + 3].toInt() and 255)
        out += String(png, i + 4, 4, Charsets.US_ASCII)
        i += 12 + len
    }
    return out
}

/** Every share this device holds for "main", in the vault's slot and its decoy slot. */
fun epochsOf(d: Device): List<UInt> = listOf(d.stored("main")!!, d.decoyStored()!!).map { KeyShare.fromBytes(it.share).epoch() }

fun emergencyTest(net: LocalNet) {
    fun sameRoster(x: Map<Int, ByteArray>, y: Map<Int, ByteArray>) = x.keys == y.keys && x.all { (k, v) -> v.contentEquals(y.getValue(k)) }
    check(EMERGENCY_ID == emergencyDeviceId().toInt() && Emergency.minPassphrase == 8, "emergency key: id 4, passphrases of at least 8")
    // ---- three Android devices with one vault: a Mac set it up, then a phone replaced the Mac ----
    val hub = TestHub("Emergency Mac")
    net.fixed += HubCandidate(hub.name, hub.address)
    val a = Device("Pixel E1", net)
    val b = Device("Pixel E2", net)
    val c = Device("Pixel E3", net)
    val (sA, sB) = setupVault(hub, a, b, "main")
    val (hR, sR, nR) = phoneAddDevice(a, b, c, "main")
    check(sA == Outcome.SetupDone(2) && sB == Outcome.SetupDone(3) && hR == Outcome.AddedDevice(1) && nR == Outcome.AddedHere(1),
        "emergency key: a vault on three phones ($sA $sB $hR $sR $nR)")
    val kept = run {
        val (h, g) = hostAndJoin(a, b)
        check(a.adopt(h) && b.adopt(g), "emergency key: two phones unlock ($h / $g)")
        val e = a.vault!!.add("emergency.example", "em", "s3cret", "")
        check(eventually { b.entry(e.id) != null }, "emergency key: the login reaches the second phone")
        a.lock(); b.lock()
        val (h2, g2) = hostAndJoin(a, c)
        check(a.adopt(h2) && c.adopt(g2) && eventually { c.entry(e.id) != null }, "emergency key: and the third ($h2 / $g2)")
        a.lock(); c.lock()
        e
    }
    val key = KeyShare.fromBytes(a.stored("main")!!.share).vaultPublicKey()
    val epoch0 = epochsOf(a).first()
    val pass = "correct horse battery"

    // ---- a seal that fails (a passphrase too short) saves nothing anywhere ----
    val short = phoneExport(a, b, c, "main", "short")
    check(short.first is Outcome.Failed && short.second is Outcome.Failed && short.third is Outcome.Failed &&
        listOf(a, b, c).all { epochsOf(it) == listOf(epoch0, epoch0) },
        "export: a key that cannot be sealed fails before anything is saved ($short)")

    // ---- export, hosted by a phone ----
    b.makingKeyFor = null; c.makingKeyFor = null
    val (eH, e1, e2) = phoneExport(a, b, c, "main", pass)
    val qr1 = (eH as? Outcome.EmergencyKeyMade)?.qr ?: error("export failed: $eH / $e1 / $e2")
    check(e1 == Outcome.EmergencyMade && e2 == Outcome.EmergencyMade && b.makingKeyFor == "Pixel E1" && c.makingKeyFor == "Pixel E1",
        "export: the host shows the key, both others \"Emergency key made\" ($eH / $e1 / $e2)")
    check(Emergency.isKey(qr1) && qr1.length == 172, "export: the key is a VULTIK1 text of 172 characters")
    check(listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 1u, epoch0 + 1u) } &&
        listOf(a, b, c).all { KeyShare.fromBytes(it.stored("main")!!.share).vaultPublicKey().contentEquals(key) },
        "export: every device holds a new share (vault slot and decoy slot); the vault key is the same")

    // ---- recover with the key and one device ----
    for (d in listOf(b, c)) {
        val r = recoverOn(d, qr1, pass)
        check(r.vault.entry(kept.id)?.password == "s3cret" && !r.vault.isDecoy && r.emergency.deviceId().toInt() == EMERGENCY_ID,
            "recover: the key, its passphrase and ${d.name} open the vault with its entries")
        r.vault.lock()
    }
    check(throws<WrongPassphraseException> { Emergency.open(qr1, "wrong passphrase") }, "recover: a wrong passphrase fails before anything else")
    run {
        val st = b.stored("main")!!
        val em = Emergency.open(qr1, pass).shareFor(KeyShare.fromBytes(st.share))
        val v = Vault.fromBytes(st.vault)
        val ch = v.unlockChallenge()
        check(throws<VultiException> { v.unlock(em.publicShares(), listOf(em.partialUnlock(ch))) }, "recover: the key alone does not open the vault")
    }

    // ---- export from the decoy vault: the same steps, nothing saved, a key of nothing ----
    val (dH, d1, d2) = phoneExport(c, a, b, "not the name", pass)
    val decoyQr = (dH as? Outcome.EmergencyKeyMade)?.qr ?: error("decoy export failed: $dH / $d1 / $d2")
    check(d1 == Outcome.EmergencyMade && d2 == Outcome.EmergencyMade && decoyQr.length == qr1.length && Emergency.isKey(decoyQr),
        "decoy export: every device shows the same screens, the host a key of the same length ($dH / $d1 / $d2)")
    check(listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 1u, epoch0 + 1u) }, "decoy export: no device saves anything")
    check(runCatching { Emergency.open(decoyQr, pass) }.isSuccess && throws<StaleKeyException> { recoverOn(a, decoyQr, pass) },
        "decoy export: its key opens with the passphrase but opens no vault")
    check(recoverOn(a, qr1, pass).also { it.vault.lock() }.emergency.epoch() == epoch0 + 1u, "decoy export: the real key still opens the vault")

    // ---- the key as a picture: no passphrase ----
    val (pH, p1, p2) = phoneExport(a, b, c, "main", null)
    val picture = (pH as? Outcome.EmergencyPictureMade)?.picture ?: error("picture export failed: $pH / $p1 / $p2")
    check(p1 == Outcome.EmergencyMade && p2 == Outcome.EmergencyMade && listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 2u, epoch0 + 2u) },
        "picture export: the same three-device export, every share moves on ($pH / $p1 / $p2)")
    check(listOf(a, b, c).all { d -> throws<StaleKeyException> { recoverOn(d, qr1, pass) } }, "picture export: it replaces the QR key")
    val size = Emergency.pictureSize
    val rgba = picture.render(size.toUInt())
    val image = pictureImage(rgba, size)
    val png = pngOf(image)
    check(pngChunks(png).toSet().all { it in setOf("IHDR", "IDAT", "IEND", "sRGB", "iCCP", "gAMA", "cHRM") },
        "picture export: the PNG holds pixels and colour only (${pngChunks(png).toSet()})")
    for (d in listOf(a, c)) {
        val r = recoverFromPicture(d, png)
        check(r.vault.entry(kept.id)?.password == "s3cret" && !r.vault.isDecoy, "picture: the saved PNG and ${d.name} open the vault, with no passphrase")
        r.vault.lock()
    }
    run {
        val r = recoverFromPicture(b, jpegOf(image, 0.7f))
        check(r.vault.entry(kept.id)?.password == "s3cret", "picture: a JPEG copy at quality 0.7 opens it too")
        r.vault.lock()
        val s = recoverFromPicture(c, jpegOf(pictureImage(rgba, size, 0.45), 0.6f))
        check(s.vault.entry(kept.id) != null, "picture: and a JPEG copy at 45% size")
        s.vault.lock()
    }
    check(picture.render(size.toUInt()).let { other -> !other.contentEquals(rgba) && recoverFromPicture(b, pngOf(pictureImage(other, size))).let { r -> (r.vault.entry(kept.id) != null).also { r.vault.lock() } } },
        "picture: Another draws a different picture of the same key")
    val gradient = java.awt.image.BufferedImage(700, 500, java.awt.image.BufferedImage.TYPE_INT_RGB).also { g ->
        for (y in 0 until 500) for (x in 0 until 700) g.setRGB(x, y, (x * 255 / 700 shl 16) or (y * 255 / 500 shl 8) or 90)
    }
    check(throws<NoKeyInPictureException> { recoverFromPicture(a, pngOf(gradient)) } &&
        throws<NoKeyInPictureException> { recoverFromPicture(a, "not an image".toByteArray()) } &&
        NoKeyInPictureException().message == "This picture doesn't open a vault",
        "picture: an image with no key says \"This picture doesn't open a vault\"")
    val (qH, q1, q2) = phoneExport(b, a, c, "not the name", null)
    val decoyPicture = (qH as? Outcome.EmergencyPictureMade)?.picture ?: error("decoy picture export failed: $qH")
    check(q1 == Outcome.EmergencyMade && q2 == Outcome.EmergencyMade && listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 2u, epoch0 + 2u) },
        "decoy picture export: the same screens, nothing saved")
    check(throws<StaleKeyException> { recoverFromPicture(a, pngOf(pictureImage(decoyPicture.render(size.toUInt()), size))) },
        "decoy picture export: its picture reads as a key and opens no vault")

    // ---- a second export replaces the first ----
    val pass2 = "another long passphrase"
    val (fH, _, _) = phoneExport(b, c, a, "main", pass2)
    val qr2 = (fH as? Outcome.EmergencyKeyMade)?.qr ?: error("second export failed: $fH")
    check(listOf(a, b, c).all { epochsOf(it) == listOf(epoch0 + 3u, epoch0 + 3u) }, "second export: the shares move on")
    check(listOf(a, b, c).all { d -> throws<StaleKeyException> { recoverFromPicture(d, png) } }, "second export: the picture no longer opens the vault on any device")

    // ---- Add device with the emergency key: only b is left ----
    val r = recoverOn(b, qr2, pass2)
    val em = r.emergency
    r.vault.lock() // the app locks before Add device, under a new approval
    b.addQrs.clear()
    val outH = b.async { b.biometrics(); it.addDeviceWithKey(b.vaults.locate("main"), em) }
    val (step, codeN) = b.addQrs.next()
    val n = Device("Pixel Replacement", net)
    val outN = n.scan(codeN)
    val aH = outH.next()
    val aN = outN.next()
    check(step == 2 && aH == Outcome.AddedDevice(1) && aN == Outcome.AddedHere(1),
        "add device with the key: no first code, the new device takes the lower free id ($step / $aH / $aN)")
    val sN = n.stored("main")!!
    val sB2 = b.stored("main")!!
    check(sameRoster(sN.roster, sB2.roster) && sN.roster.getValue(1).contentEquals(n.identity.publicKey()) &&
        listOf(sN, sB2).map { KeyShare.fromBytes(it.share) }.all { it.epoch() == epoch0 + 4u && it.vaultPublicKey().contentEquals(key) },
        "add device with the key: both hold the new roster and shares of the same vault key")
    val (uH, uG) = hostAndJoin(n, b)
    check(n.adopt(uH) && b.adopt(uG) && eventually { n.entry(kept.id)?.password == "s3cret" },
        "add device with the key: the new device unlocks with the survivor and gets the entries ($uH / $uG)")
    n.lock(); b.lock()
    check(throws<StaleKeyException> { recoverOn(b, qr2, pass2) }, "add device with the key: the key is spent")
    val (oH, oG) = hostAndJoin(b, c)
    check(oH is Outcome.Failed && oG is Outcome.Failed, "add device with the key: the device it replaced can no longer unlock ($oH / $oG)")
}

// ------------------------------------------------------- two-device vaults

/** Add vault on [host] (id 1) with [guests] scanning its codes in turn: one guest for two devices, two for three. */
fun phoneSetup(host: Device, guests: List<Device>, vaultName: String): Pair<Outcome, List<Outcome>> {
    host.setupQrs.clear()
    val outH = host.async { host.biometrics(); it.hostSetup(host.vaults.locate(vaultName), guests.size + 1) }
    val outs = guests.mapIndexed { i, g ->
        val (step, qr) = host.setupQrs.next()
        if (step != i + 1) error("setup codes out of order")
        g.scan(qr)
    }
    return outH.next() to outs.map { it.next() }
}

/** Export emergency key in a two-device vault: [host] shows one code, [guest] scans it. */
fun phoneExportTwo(host: Device, guest: Device, vaultName: String, passphrase: String?): Pair<Outcome, Outcome> {
    host.emergencyQrs.clear()
    val outH = host.async { host.biometrics(); it.exportEmergencyKey(host.vaults.locate(vaultName), passphrase) }
    val (step, qr) = host.emergencyQrs.next()
    if (step != 1) error("emergency codes out of order")
    val outG = guest.scan(qr)
    return outH.next() to outG.next()
}

fun membersOf(st: VaultState?): List<Int> = st?.let { s -> KeyShare.fromBytes(s.share).members().map { it.toInt() and 0xff } } ?: emptyList()

fun twoDeviceTest(net: LocalNet) {
    val pass = "two devices passphrase"

    // ---- a phone hosts a three-device setup ----
    run {
        val g = Device("Pixel S1", net); val h = Device("Pixel S2", net); val i = Device("Pixel S3", net)
        val (oG, outs) = phoneSetup(g, listOf(h, i), "three")
        val hosted = oG as? Outcome.SetupHosted
        check(hosted != null && hosted.emergency == null && hosted.check == null && outs == listOf(Outcome.SetupDone(2), Outcome.SetupDone(3)),
            "phone hosts setup, three devices: host unlocked, guests get ids 2 and 3 ($oG / $outs)")
        check(synchronized(h.stages) { h.stages.toList() } == listOf(Stage.WAITING_FOR_OTHER_PHONE, Stage.CREATING_VAULT),
            "phone hosts setup, three devices: the first guest waits for the third device")
        val e = hosted!!.vault.add("three.example", "u", "p3", "")
        hosted.vault.lock()
        val sG = g.stored("three")!!
        check(sG.roster.keys == setOf(1, 2, 3) && sG.deviceId == 1 && membersOf(sG) == listOf(1, 2, 3) && sG.keyUnchecked == null &&
            sG.names[2] == "Pixel S2" && sG.names[3] == "Pixel S3",
            "phone hosts setup, three devices: the host saved roster 1-3, no flag, the guests' names")
        check(h.stored("three")!!.names[1] == "Pixel S1", "phone hosts setup: a guest has the host's name from names")
        val (u1, u2) = hostAndJoin(h, g, "three")
        check(h.adopt(u1) && g.adopt(u2) && eventually { h.entry(e.id)?.password == "p3" },
            "phone hosts setup, three devices: guest and host unlock, the host's entry arrives ($u1 / $u2)")
        h.lock(); g.lock()
        val (u3, u4) = hostAndJoin(h, i, "three")
        check(h.adopt(u3) && i.adopt(u4), "phone hosts setup, three devices: the two guests unlock together ($u3 / $u4)")
        h.lock(); i.lock()
    }

    // ---- a phone hosts a two-device setup ----
    val a = Device("Pixel T1", net)
    val b = Device("Pixel T2", net)
    val (oA, outsB) = phoneSetup(a, listOf(b), "two")
    val hosted = oA as? Outcome.SetupHosted ?: error("two-device setup failed: $oA / $outsB")
    val em = hosted.emergency
    check(em != null && em.deviceId().toInt() == EMERGENCY_ID && hosted.check != null && outsB == listOf(Outcome.SetupDone(2)),
        "two devices: the host holds the key's share in memory, the guest is id 2 ($oA / $outsB)")
    check(synchronized(b.stages) { b.stages.toList() } == listOf(Stage.CREATING_VAULT),
        "two devices: the guest goes straight to \"Creating vault\" (no \"Now scan with your third device\")")
    val kept = hosted.vault.add("two.example", "u2", "s3cret2", "")
    // The key screens, while the host is unlocked: a QR under a passphrase.
    val qr0 = sealEmergencyKey(em!!, pass, "two")
    em.destroy()
    run {
        val sA = a.vaults.let { hosted.vault.slot.state!! }
        check(sA.roster.keys == setOf(1, 2) && membersOf(sA) == listOf(1, 2, 4) && sA.keyUnchecked == 0u && sA.keyNotChecked() &&
            sA.devices() == listOf(1, 2), "two devices: roster 1 and 2, members 1, 2, 4, the flag \"key not checked\" at epoch 0")
        check(hosted.vault.decoySlot!!.state!!.keyUnchecked == null, "two devices: the decoy slot keeps no flag")
        val sB = b.stored("two")!!
        check(sB.roster.keys == setOf(1, 2) && membersOf(sB) == listOf(1, 2, 4) && sB.keyUnchecked == null,
            "two devices: the guest has the same roster and members, and no flag")
        check(throws<NotThisVaultKeyException> { hosted.check!!.check(Emergency.open(decoyEmergencyKey(1u, pass, "two"), pass)) } &&
            hosted.vault.slot.state!!.keyNotChecked(), "two devices: the check refuses a key that isn't this vault's; the flag stays")
        hosted.check!!.check(Emergency.open(qr0, pass))
        check(!hosted.vault.slot.state!!.keyNotChecked(), "two devices: the check passes with the saved key and clears the flag")
        hosted.check!!.close()
        hosted.vault.lock()
        check(a.stored("two")!!.keyUnchecked == null, "two devices: the cleared flag is saved")
    }

    // ---- both unlock; either device and the key open it ----
    val (h1, g1) = hostAndJoin(b, a, "two")
    check(b.adopt(h1) && a.adopt(g1) && eventually { b.entry(kept.id)?.password == "s3cret2" },
        "two devices: both devices unlock together and the entry arrives ($h1 / $g1)")
    b.lock(); a.lock()
    for (d in listOf(a, b)) {
        val r = recoverOn(d, qr0, pass, "two")
        check(r.vault.entry(kept.id)?.password == "s3cret2", "two devices: ${d.name} and the key open the vault")
        r.vault.lock()
    }

    // ---- export with one guest: the old key is revoked, the check ends it ----
    val (xH, xG) = phoneExportTwo(b, a, "two", pass)
    val made = xH as? Outcome.EmergencyKeyMade ?: error("two-device export failed: $xH / $xG")
    check(xG == Outcome.EmergencyMade && made.check != null, "two-device export: one guest, the host's run ends with the check ($xH / $xG)")
    check(listOf(a, b).all { d -> throws<StaleKeyException> { recoverOn(d, qr0, pass, "two") } }, "two-device export: the old key is revoked")
    val sB1 = b.stored("two")!!
    check(membersOf(sB1) == listOf(1, 2, 4) && sB1.keyNotChecked() && sB1.keyUnchecked == KeyShare.fromBytes(sB1.share).epoch() &&
        a.stored("two")!!.keyUnchecked == null, "two-device export: members 1, 2, 4 again; the host's flag at the new epoch")
    check(throws<NotThisVaultKeyException> { made.check!!.check(Emergency.open(qr0, pass)) }, "two-device export: the check refuses the old key")
    made.check!!.check(Emergency.open(made.qr, pass))
    made.check!!.close()
    check(!b.stored("two")!!.keyNotChecked(), "two-device export: the check clears the flag")
    val qr1 = made.qr
    check(recoverOn(a, qr1, pass, "two").also { it.vault.lock() }.vault.isDecoy.not(), "two-device export: the new key and the guest open it")

    // ---- the same export from the decoy vault: one scan, a check that passes, nothing saved ----
    run {
        val before = listOf(a, b).map { epochsOf2(it, "two") }
        val (dH, dG) = phoneExportTwo(a, b, "not the name", pass)
        val dm = dH as? Outcome.EmergencyKeyMade ?: error("decoy two-device export failed: $dH / $dG")
        check(dG == Outcome.EmergencyMade && dm.check != null, "decoy two-device export: the same screens, with the check")
        dm.check!!.check(Emergency.open(dm.qr, pass))
        check(throws<NotThisVaultKeyException> { dm.check!!.check(Emergency.open(qr0, pass)) }, "decoy two-device export: the check answers as in the vault")
        dm.check!!.close()
        check(listOf(a, b).map { epochsOf2(it, "two") } == before && a.stored("two")!!.keyUnchecked == null && a.decoyStored()!!.keyUnchecked == null,
            "decoy two-device export: nothing saved, no flag anywhere")
    }

    // ---- Add device with both: three devices, the key revoked ----
    val c = Device("Pixel T3", net)
    val (aH, aS, aN) = phoneAddDevice(a, b, c, "two")
    check(aH == Outcome.AddedDevice(3) && aS == Outcome.Added && aN == Outcome.AddedHere(3),
        "two devices, Add device: the new device takes id 3 ($aH / $aS / $aN)")
    check(listOf(a, b, c).all { d -> d.stored("two")!!.let { it.roster.keys == setOf(1, 2, 3) && membersOf(it) == listOf(1, 2, 3) && !it.keyNotChecked() } },
        "two devices, Add device: three devices now, members 1, 2, 3")
    check(listOf(a, b, c).all { d -> throws<StaleKeyException> { recoverOn(d, qr1, pass, "two") } }, "two devices, Add device: the key is revoked")
    val (n1, n2) = hostAndJoin(c, b, "two")
    check(c.adopt(n1) && b.adopt(n2) && eventually { c.entry(kept.id) != null }, "two devices, Add device: the new device unlocks ($n1 / $n2)")
    c.lock(); b.lock()

    // ---- recovery in a two-device vault, then an export makes it a two-device vault with a key ----
    val d = Device("Pixel R1", net)
    val e = Device("Pixel R2", net)
    val (oD, _) = phoneSetup(d, listOf(e), "rec")
    val hd = oD as? Outcome.SetupHosted ?: error("second two-device setup failed: $oD")
    val recKept = hd.vault.add("rec.example", "r", "rpw", "")
    val qrR = sealEmergencyKey(hd.emergency!!, pass, "rec")
    hd.emergency!!.destroy(); hd.check!!.close(); hd.vault.lock()
    // The host's entry reaches the other device at their first unlock together.
    run {
        val (w1, w2) = hostAndJoin(e, d, "rec")
        check(e.adopt(w1) && d.adopt(w2) && eventually { e.entry(recKept.id) != null }, "two devices, recovery: the vault is on both ($w1 / $w2)")
        e.lock(); d.lock()
    }
    // d is lost: e and the key.
    val r = recoverOn(e, qrR, pass, "rec")
    val emR = r.emergency
    r.vault.lock()
    e.addQrs.clear()
    val outH = e.async { e.biometrics(); it.addDeviceWithKey(e.vaults.locate("rec"), emR) }
    val (_, codeN) = e.addQrs.next()
    val f = Device("Pixel R3", net)
    val outN = f.scan(codeN)
    val rH = outH.next(); val rN = outN.next()
    check(rH == Outcome.AddedDevice(1) && rN == Outcome.AddedHere(1), "two devices, recovery: the new device takes id 1 ($rH / $rN)")
    val sE = e.stored("rec")!!
    check(sE.roster.keys == setOf(1, 2) && membersOf(sE) == listOf(1, 2, 3) && sE.devices() == listOf(1, 2),
        "two devices, recovery: two devices again, no key")
    val (q1, q2) = hostAndJoin(f, e, "rec")
    check(f.adopt(q1) && e.adopt(q2) && eventually { f.entry(recKept.id)?.password == "rpw" }, "two devices, recovery: the new device unlocks ($q1 / $q2)")
    f.lock(); e.lock()
    val (yH, yG) = phoneExportTwo(f, e, "rec", null)
    val pic = yH as? Outcome.EmergencyPictureMade ?: error("export after recovery failed: $yH / $yG")
    check(yG == Outcome.EmergencyMade && pic.check != null && listOf(e, f).all { membersOf(it.stored("rec")) == listOf(1, 2, 4) },
        "two devices, recovery: the next export (both devices) makes it a two-device vault with a key")
    val size = Emergency.pictureSize
    val png = pngOf(pictureImage(pic.picture.render(size.toUInt()), size))
    val rr = recoverFromPicture(e, png, "rec")
    check(rr.vault.entry(recKept.id)?.password == "rpw", "two devices, recovery: the new picture key opens it")
    rr.vault.lock()
    pic.check!!.close()
}

/** This device's shares for [name], in the vault's slot and its decoy slot. */
fun epochsOf2(d: Device, name: String): List<UInt> = listOf(d.stored(name)!!, d.decoyStored()!!).map { KeyShare.fromBytes(it.share).epoch() }
