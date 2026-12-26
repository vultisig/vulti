// The engine test's harness: software keys in place of the keystore, the
// phone's files in memory, the loopback network, a scripted phone, and the
// checks. Everything here is shared by the test files beside it.
import com.vulti.engine.*
import uniffi.vulti_ffi.*
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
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

fun p256Pair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

fun toX963(key: java.security.PublicKey): ByteArray = (key as ECPublicKey).let { byteArrayOf(4) + fixed32(it.w.affineX) + fixed32(it.w.affineY) }

/** A device identity in software. [seed] null: the ML-DSA key is missing, and every handshake fails. */
class SoftwareIdentity : IdentityKeyProvider {
    private val pair = p256Pair()
    private val pub = toX963(pair.public)
    @Volatile var seed: ByteArray? = newPqIdentitySeed()
    override fun publicKey() = pub.copyOf()
    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(message); sign() }
    override fun pqSeed(): ByteArray = seed?.copyOf() ?: throw VultiException.DeviceKey("no ML-DSA key")
}

/** Software stand-in for the keystore quick key: usable only until [authorizedUntil] (ms). */
class WindowKey(private val windowMs: Long) : DeviceKeyProvider {
    private val pair = p256Pair()
    /** The public half, X9.63 (what the app reads from the keystore certificate, with no approval). */
    val publicKey: ByteArray = toX963(pair.public)
    @Volatile var authorizedUntil = 0L
    @Volatile var uses = 0
    fun authenticate() { authorizedUntil = System.currentTimeMillis() + windowMs }
    /** How long each operation takes (a slow hardware key). */
    @Volatile var slowMs = 0L
    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        if (System.currentTimeMillis() > authorizedUntil) throw VultiException.DeviceKey("user not authenticated")
        if (slowMs > 0) Thread.sleep(slowMs)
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
    private var next = 0

    val slotCount: Int @Synchronized get() = slots?.size ?: 0
    val inboxCount: Int @Synchronized get() = items.size

    @Synchronized override fun hasSlots() = slots != null
    @Synchronized override fun slotNames(): List<String> = slots?.keys?.toList().orEmpty()
    private var noVault = false
    @Synchronized override fun noVaultMark() = noVault
    @Synchronized override fun setNoVaultMark(on: Boolean) { noVault = on }
    @Synchronized override fun createSlots(files: Map<String, ByteArray>) { if (slots == null) slots = files.toMutableMap() }
    @Synchronized override fun readSlot(tag: String) = slots!![tag]
    /** Tests: called before each slot write (one that throws: the write never happens), and after each. */
    @Volatile var beforeSlotWrite: (() -> Unit)? = null
    @Volatile var afterSlotWrite: (() -> Unit)? = null
    @Synchronized override fun writeSlot(tag: String, blob: ByteArray) { beforeSlotWrite?.invoke(); slots!![tag] = blob; afterSlotWrite?.invoke() }
    @Synchronized override fun deleteSlot(tag: String) { slots!!.remove(tag) }
    @Synchronized override fun deleteAllSlots() { slots = null }
    override fun loadMain() = main
    override fun saveMain(vault: ByteArray?) { main = vault }
    override fun loadQuick() = quick
    @Synchronized override fun saveQuick(bytes: ByteArray?) { quick = bytes; quickWrites++ }
    /** The decoy's quick store (Get held). */
    var decoyQuick: ByteArray? = null
    override fun loadDecoyQuick() = decoyQuick
    @Synchronized override fun saveDecoyQuick(bytes: ByteArray?) { decoyQuick = bytes }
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
    @Synchronized override fun addInbox(item: ByteArray, note: ByteArray?) = addInbox(item, note, null)
    val metas = LinkedHashMap<String, ByteArray>()
    @Volatile var done: ByteArray? = null
    override fun loadInboxDone() = done
    override fun saveInboxDone(bytes: ByteArray?) { done = bytes }
    @Synchronized override fun inboxMeta(): Map<String, ByteArray> = metas.toMap()
    val peerNotes = LinkedHashMap<String, ByteArray>()
    @Volatile var peers: ByteArray? = null
    override fun loadPeers() = peers
    override fun savePeers(bytes: ByteArray?) { peers = bytes }
    @Volatile var ownerKeys: ByteArray? = null
    override fun loadOwnerKeys() = ownerKeys
    override fun saveOwnerKeys(bytes: ByteArray?) { ownerKeys = bytes }
    @Synchronized override fun inboxPeerNotes(): Map<String, ByteArray> = peerNotes.toMap()
    @Synchronized override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?) = addInbox(item, note, meta, null)
    /** The storage refuses inbox items (a full disk). */
    @Volatile var failInbox = false
    @Synchronized override fun addInbox(item: ByteArray, note: ByteArray?, meta: ByteArray?, peerNotes: ByteArray?) {
        if (failInbox) throw java.io.IOException("no space left")
        val id = "item${next++}"
        if (peerNotes != null) this.peerNotes[id] = peerNotes
        items[id] = item
        if (meta != null) metas[id] = meta
        // Never two at the same time, so "newest first" is the order they were saved in.
        clock = maxOf(System.currentTimeMillis(), clock + 1)
        times[id] = clock
        if (note != null) notes[id] = note
    }
    @Synchronized override fun removeInbox(id: String) { items.remove(id); notes.remove(id); times.remove(id); metas.remove(id); peerNotes.remove(id) }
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
    var mainLog: ByteArray? = null
    var inboxLog: ByteArray? = null
    override fun loadMainLog() = mainLog
    override fun saveMainLog(bytes: ByteArray?) { mainLog = bytes }
    override fun loadInboxLog() = inboxLog
    override fun saveInboxLog(bytes: ByteArray?) { inboxLog = bytes }
    var peerActivity: ByteArray? = null
    override fun loadPeerActivity() = peerActivity
    override fun savePeerActivity(bytes: ByteArray?) { peerActivity = bytes }
    @Volatile var lockedBots: ByteArray? = null
    @Volatile var lockedGrants: ByteArray? = null
    override fun loadLockedBots() = lockedBots
    override fun saveLockedBots(bytes: ByteArray?) { lockedBots = bytes }
    override fun loadLockedGrants() = lockedGrants
    override fun saveLockedGrants(bytes: ByteArray?) { lockedGrants = bytes }
    override fun loadDevicePackage() = devicePackage
    override fun saveDevicePackage(bytes: ByteArray?) { devicePackage = bytes }
    override fun loadWaitingShare() = waitingShare
    override fun saveWaitingShare(bytes: ByteArray?) { waitingShare = bytes }
    @Volatile var tailcat: ByteArray? = null
    override fun loadTailcat() = tailcat
    override fun saveTailcat(bytes: ByteArray?) { tailcat = bytes }
    @Volatile var activity: ByteArray? = null
    override val keepsActivity get() = true
    override fun loadActivity() = activity
    override fun saveActivity(bytes: ByteArray?) { activity = bytes }
    @Volatile var uses: ByteArray? = null
    override fun loadUses() = uses
    override fun saveUses(bytes: ByteArray?) { uses = bytes }
    @Volatile var lockedRecent: ByteArray? = null
    override fun loadLockedRecent() = lockedRecent
    override fun saveLockedRecent(bytes: ByteArray?) { lockedRecent = bytes }
    @Volatile var appLinks: ByteArray? = null
    override fun loadAppLinks() = appLinks
    override fun saveAppLinks(bytes: ByteArray?) { appLinks = bytes }

    /** The blobs directory. */
    val blobs = ConcurrentHashMap<String, ByteArray>()
    override fun hasBlob(id: String) = blobs.containsKey(id)
    override fun readBlob(id: String) = blobs[id]
    override fun writeBlob(id: String, blob: ByteArray) { blobs[id] = blob }
    override fun deleteBlob(id: String) { blobs.remove(id) }
    override fun deleteAllBlobs() { blobs.clear() }

    /** member/blobs/: the files shared with this device. */
    val memberBlobs = ConcurrentHashMap<String, ByteArray>()
    override fun memberBlobs() = memberBlobs.keys.toList()
    override fun readMemberBlob(id: String) = memberBlobs[id]
    override fun writeMemberBlob(id: String, blob: ByteArray) { memberBlobs[id] = blob }
    override fun deleteMemberBlob(name: String) { memberBlobs.remove(name) }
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
    /** Until then (ms) the finder sees nothing: the owner's device not visible yet. */
    @Volatile var hiddenUntil = 0L
    val finder = HubFinder {
        if (System.currentTimeMillis() < hiddenUntil) return@HubFinder emptyList()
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
    /** By device name: the only instances it finds (none set: all of them). Read when an instance is found, so set it before the device starts. */
    val finds = ConcurrentHashMap<String, Set<String>>()
    fun syncBrowser(device: String) = object : SyncBrowser {
        var mine: Pair<(SyncInstance) -> Unit, (String) -> Unit>? = null
        override fun start(all: (SyncInstance) -> Unit, lost: (String) -> Unit) {
            val found = { i: SyncInstance -> if (finds[device]?.contains(i.name) != false) all(i) }
            val p = found to lost
            mine = p; browsers.add(p)
            autoAds.forEach { (n, a) -> found(SyncInstance(n, a)) }
        }
        override fun stop() { mine?.let { browsers.remove(it) }; mine = null }
    }
}

// Local network only: the tailcat checks (TailcatTests.kt) turn it on for their own devices.
// deadMs: a link's thread pings between messages, and a slow CI runner can spend over a
// second on one (the first reconcile makes the decoy), so a link lasts 5 s without a frame.
val fast = EngineConfig(helloTimeoutMs = 5_000, pingMs = 300, deadMs = 5_000, bindAddress = InetAddress.getLoopbackAddress(), autoYieldMs = 300, autoRetryMs = 500,
    tailcat = false)

/** One phone: identity, store, engine, a scripted user, quick tier. */
class Device(val name: String, net: LocalNet, windowMs: Long = 2_000, val config: EngineConfig = fast) {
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
    /** Add the watch: the code for the vault's other device. */
    val cosignQrs = LinkedBlockingQueue<String>()
    /** Export emergency key, host: the two codes, in order; guest: the host's name from "Making an emergency key". */
    val emergencyQrs = LinkedBlockingQueue<Pair<Int, String>>()
    /** Rename vault, host: the codes, in order (step to code). */
    val renameQrs = LinkedBlockingQueue<Pair<Int, String>>()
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
    val auto = AutoSync(identity, vaults, net.syncAdvertiser(), net.syncBrowser(name), name, object : AutoSyncListener {
        override fun onLink(link: Link) { autoLinks.add(link) }
        override fun onDeviceSynced(atMs: Long) { deviceSynced++ }
        override fun onMemberUpdated(atMs: Long) { memberUpdated++ }
        override fun onNoLongerShared() { noLongerShared++ }
        override fun onCodePiece(host: String, username: String, piece: Totp, backId: String?) {
            codePieces.add(Triple(host, username, piece))
            backId?.let { backPieces.add(it) }
        }
        override fun onCodeBack(id: String) { codeBacks.add(id) }
        override fun onCodeAsk(ask: MemberAsk) { codeAsks.add(ask) }
        override fun onCodeAskPiece(ask: MemberAsk, piece: Totp) { askPieces.add(ask to piece) }
        override fun onCodeAskDone(id: String) { asksDone.add(id) }
        override fun onCodeAnswer(ask: MyAsk) { answers.add(ask) }
        override fun onScanAsk(id: String, purpose: String, by: String) { scanAsks.add(Triple(id, purpose, by)) }
        override fun onScanAskEnd(id: String) { scanEnds.add(id) }
        override fun onLoginAsk(ask: LoginAsk) { loginAskList.add(ask) }
        override fun onLoginAskDone(id: String) { loginAskDone.add(id) }
        override fun onLoginAnswer(ask: MyLoginAsk) { loginAnswers.add(ask) }
    }, config, { key.publicKey })
    /** Ask first (SPEC.md 6.33): asks for logins shown here, their ids once gone, and (a bot) its answers. */
    val loginAskList = java.util.concurrent.CopyOnWriteArrayList<LoginAsk>()
    val loginAskDone = java.util.concurrent.CopyOnWriteArrayList<String>()
    val loginAnswers = java.util.concurrent.CopyOnWriteArrayList<MyLoginAsk>()
    /** `scan_ask` from another device of the vault (id, what for, by), and `scan_ask_end` ids. */
    val scanAsks = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, String>>()
    val scanEnds = java.util.concurrent.CopyOnWriteArrayList<String>()
    /** Pieces of codes other devices sent after their Get ("Codes need two devices"). */
    val codePieces = java.util.concurrent.CopyOnWriteArrayList<Triple<String, String, Totp>>()
    /** Ids of the pieces that came asking for the code back, and of this device's own that were answered. */
    val backPieces = java.util.concurrent.CopyOnWriteArrayList<String>()
    val codeBacks = java.util.concurrent.CopyOnWriteArrayList<String>()
    val codeAsks = java.util.concurrent.CopyOnWriteArrayList<MemberAsk>()
    val askPieces = java.util.concurrent.CopyOnWriteArrayList<Pair<MemberAsk, Totp>>()
    val asksDone = java.util.concurrent.CopyOnWriteArrayList<String>()
    val answers = java.util.concurrent.CopyOnWriteArrayList<MyAsk>()
    init { if (System.getenv("AUTO_LOG") != null) auto.log = { println("      [$name] $it") } }
    /** The auto links that are up now. */
    fun liveAutoLinks() = autoLinks.filter { it.linked }
    /** How many times the user was asked for biometrics. */
    @Volatile var approvals = 0
    /** Share host: the names "Share with <name>?" asked about. */
    val asked = LinkedBlockingQueue<String>()
    /** Unlock guest: the hosts said to refresh their keys, and the answer given. */
    val refreshAsked = LinkedBlockingQueue<String>()
    @Volatile var refreshAnswer = true
    /** Share guest: the picture's steps, in order. */
    val shareSteps = java.util.concurrent.CopyOnWriteArrayList<ShareProgress>()
    /** Share host: the other phone's progress, as this device draws it. */
    val sendSteps = java.util.concurrent.CopyOnWriteArrayList<ShareProgress>()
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
            override fun onCosignerQr(qr: String) { cosignQrs.put(qr) }
            override fun onJoin(progress: JoinProgress) { joins.add(progress) }
            override fun onEmergencyQr(step: Int, qr: String) { emergencyQrs.put(step to qr) }
            override fun onRenameQr(step: Int, qr: String) { renameQrs.put(step to qr) }
            override fun onSetupQr(step: Int, devices: Int, qr: String) { setupQrs.put(step to qr) }
            override fun onMakingKey(hostName: String) { makingKeyFor = hostName }
            override fun onQr(qr: String) { this@Device.qr = qr; qrs.put(qr) }
            override fun onShareAsk(name: String) { asked.put(name) }
            // "<name> will refresh its key": answered by [refreshAnswer], and noted in [refreshAsked].
            override fun onRefreshAsk(name: String) { refreshAsked.put(name); engine.answerRefresh(refreshAnswer) }
            override fun onShareProgress(progress: ShareProgress) { shareSteps.add(progress) }
            override fun onShareSending(progress: ShareProgress) { sendSteps.add(progress) }
            // "Get shared logins?" when the package arrives; the first [staleApprovals] answers come with a lapsed approval.
            override fun onShareApproval() {
                shareAsks++
                if (staleApprovals > 0) { staleApprovals--; approvals++ } else biometrics()
                engine.approveShare(true)
            }
        }, config, quick, { key.publicKey })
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
        it.joinShare(s.qr, s.tailcat)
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
            override fun onContents(contents: VaultContents) { quick.noteEntries(u.vault.vaultBytes, contents.entries, u.vault); quick.rebuildIfApproved() }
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

    /** An approval, then the quick store rebuilt from the unlocked vault's entries now. */
    fun rebuildQuick() { biometrics(); quick.noteEntries(vault!!.vaultBytes, entries(), vault); quick.rebuildIfApproved() }

    fun entries() = vault?.contents?.entries ?: emptyList()
    fun entry(id: String) = vault?.entry(id)

    /** The user passes biometrics. */
    fun biometrics() { approvals++; key.authenticate(); quick.approved() }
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
class Proxy(private val target: InetSocketAddress, port: Int = 0) {
    private val server = ServerSocket(port, 50, InetAddress.getLoopbackAddress())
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

/** [host] hosts an unlock and [guest] scans its code; true when both took the unlocked vault (else the outcomes are printed). */
fun unlockBoth(host: Device, guest: Device, vaultName: String = "main"): Boolean {
    val (h, g) = hostAndJoin(host, guest, vaultName)
    return (host.adopt(h) && guest.adopt(g)).also { if (!it) println("      unlock: $h / $g") }
}

/** Two phones set up a vault with [hub] as the Mac; true when they became devices 2 and 3 (else the outcomes are printed). */
fun setupVault(hub: TestHub, a: Device, b: Device, vaultName: String): Boolean {
    val setupId = randomBytes(16)
    val outA = a.scan(hub.offer(SessionPurpose.PAIR, null, vaultName))
    val pA = hub.pairOne(2, setupId)
    val outB = b.scan(hub.offer(SessionPurpose.PAIR, null, vaultName))
    val pB = hub.pairOne(3, setupId)
    hub.runSetup(pA, pB, setupId)
    val out = outA.next() to outB.next()
    return (out == (Outcome.SetupDone(2) to Outcome.SetupDone(3))).also { if (!it) println("      setup: $out") }
}

/** A test Mac on this network. */
fun LocalNet.hub(name: String) = TestHub(name).also { fixed += HubCandidate(it.name, it.address) }

/** Waits for what the next steps depend on; the run stops if it never comes. */
fun waitFor(what: String, cond: () -> Boolean) { if (!eventually(cond = cond)) error("timed out: $what") }

fun sameRoster(x: Map<Int, ByteArray>, y: Map<Int, ByteArray>) = x.keys == y.keys && x.all { (k, v) -> v.contentEquals(y.getValue(k)) }

/** The epochs of this device's shares of the vault [name], in its slot and the decoy slot. */
fun epochsOf(d: Device, name: String = "main"): List<UInt> = listOf(d.stored(name)!!, d.decoyStored()!!).map { KeyShare.fromBytes(it.share).epoch() }

/** The ids a stored share was dealt to. */
fun membersOf(st: VaultState?): List<Int> = st?.let { s -> KeyShare.fromBytes(s.share).members().map { it.toInt() and 0xff } } ?: emptyList()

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
fun unlockWithHub(hub: TestHub, d: Device, vaultName: String = "main"): TestHub.HubLink = hub.HubLink(unlockPeer(hub, d, vaultName))

/** The same, with the Mac's side of the link left to the test. */
fun unlockPeer(hub: TestHub, d: Device, vaultName: String = "main"): HubPeer {
    val out = d.scan(hub.offer(SessionPurpose.UNLOCK, hub.others(), vaultName))
    val p = hub.opened.next()
    val challenge = hub.vault.unlockChallenge()
    p.send(mapOf("t" to "unlock_request", "challenge" to B64.encode(challenge), "name" to hub.name))
    hub.expect(p, "partial")
    p.send(mapOf("t" to "partial", "partial" to B64.encode(hub.share.partialUnlock(challenge))))
    val o = out.next()
    if (!d.adopt(o)) error("unlock with the Mac failed: $o")
    return p
}
