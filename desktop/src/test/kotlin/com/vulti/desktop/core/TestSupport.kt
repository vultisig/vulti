// What the desktop core's tests share: software keys and an in-memory store
// for the phones, a local network on loopback, a phone running the real
// Android engine (com.vulti.engine) the way its app does, and a desktop model
// on a DevPlatform in a temporary folder.
package com.vulti.desktop.core

import com.vulti.desktop.platform.common.Ec
import com.vulti.desktop.platform.common.SoftIdentityKey
import com.vulti.desktop.platform.dev.DevPlatform
import com.vulti.desktop.platform.dev.SoftwareDeviceKey
import com.vulti.engine.Advertiser
import com.vulti.engine.AutoSync
import com.vulti.engine.AutoSyncListener
import com.vulti.engine.DeviceStore
import com.vulti.engine.Engine
import com.vulti.engine.EngineConfig
import com.vulti.engine.EngineListener
import com.vulti.engine.HubCandidate
import com.vulti.engine.HubFinder
import com.vulti.engine.Link
import com.vulti.engine.Outcome
import com.vulti.engine.QuickTier
import com.vulti.engine.SyncAdvertiser
import com.vulti.engine.SyncBrowser
import com.vulti.engine.SyncInstance
import com.vulti.engine.VaultSession
import com.vulti.engine.Vaults
import com.vulti.engine.readScan
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.VaultContents
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.interfaces.ECPublicKey
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

fun softIdentity(): SoftIdentityKey = Ec.generate().let { SoftIdentityKey(Ec.x963(it.public as ECPublicKey), it.private, uniffi.vulti_ffi.newPqIdentitySeed()) }

/** A phone's files, in memory: opaque blobs by tag, as the real ones. */
class MemoryStore : DeviceStore {
    /** Runs first whenever the main vault is asked for: a test can hold a thread there. */
    @Volatile var onLoadMain: () -> Unit = {}
    private var slots: MutableMap<String, ByteArray>? = null
    @Volatile var main: ByteArray? = null
    @Volatile var quick: ByteArray? = null
    private val items = LinkedHashMap<String, ByteArray>()
    private var next = 0
    val blobs = ConcurrentHashMap<String, ByteArray>()

    @Synchronized override fun hasSlots() = slots != null
    @Synchronized override fun createSlots(files: Map<String, ByteArray>) { if (slots == null) slots = files.toMutableMap() }
    @Synchronized override fun readSlot(tag: String) = slots!![tag]
    @Synchronized override fun writeSlot(tag: String, blob: ByteArray) { slots!![tag] = blob }
    @Synchronized override fun deleteSlot(tag: String) { slots!!.remove(tag) }
    @Synchronized override fun deleteAllSlots() { slots = null }
    override fun loadMain(): ByteArray? { onLoadMain(); return main }
    override fun saveMain(vault: ByteArray?) { main = vault }
    override fun loadQuick() = quick
    @Synchronized override fun saveQuick(bytes: ByteArray?) { quick = bytes }
    private var membership: ByteArray? = null
    @Synchronized override fun loadMembership() = membership
    @Synchronized override fun saveMembership(bytes: ByteArray?) { membership = bytes }
    private var shared: ByteArray? = null
    private var sharedQuick: ByteArray? = null
    private var pkg: ByteArray? = null
    @Synchronized override fun loadShared() = shared
    @Synchronized override fun saveShared(vault: ByteArray?) { shared = vault }
    @Synchronized override fun loadSharedQuick() = sharedQuick
    @Synchronized override fun saveSharedQuick(bytes: ByteArray?) { sharedQuick = bytes }
    @Synchronized override fun loadPackage() = pkg
    @Synchronized override fun savePackage(bytes: ByteArray?) { pkg = bytes }
    // Automatic sync.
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
    override fun loadDevicePackage() = devicePackage
    override fun saveDevicePackage(bytes: ByteArray?) { devicePackage = bytes }
    override fun loadWaitingShare() = waitingShare
    override fun saveWaitingShare(bytes: ByteArray?) { waitingShare = bytes }
    val inboxCount: Int @Synchronized get() = items.size
    @Synchronized override fun inbox(): Map<String, ByteArray> = items.toMap()
    @Synchronized override fun addInbox(item: ByteArray) { items["item${next++}"] = item }
    @Synchronized override fun removeInbox(id: String) { items.remove(id) }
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

/**
 * The local network: every advertised host, found by every device. And for
 * automatic sync, the instances with TXT auto=1 (android/engine-test's
 * LocalNet): seen by every SyncBrowser, and, being `_vulti._tcp` like any
 * host, by a QR guest's finder too, which must get past them.
 */
class LocalNet {
    val advertised = ConcurrentHashMap<String, InetSocketAddress>()
    val finder = HubFinder { advertised.map { (n, a) -> HubCandidate(n, a) } }
    fun advertiser(): Advertiser = object : Advertiser {
        var mine: String? = null
        override fun start(name: String, port: Int) { mine = name; advertised[name] = InetSocketAddress(InetAddress.getLoopbackAddress(), port) }
        override fun stop() { mine?.let { advertised.remove(it) } }
    }

    val autoAds = ConcurrentHashMap<String, InetSocketAddress>()
    private val browsers = java.util.concurrent.CopyOnWriteArrayList<Pair<(SyncInstance) -> Unit, (String) -> Unit>>()
    fun syncAdvertiser(): SyncAdvertiser = object : SyncAdvertiser {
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
    fun syncBrowser(): SyncBrowser = object : SyncBrowser {
        var mine: Pair<(SyncInstance) -> Unit, (String) -> Unit>? = null
        override fun start(found: (SyncInstance) -> Unit, lost: (String) -> Unit) {
            val p = found to lost
            mine = p; browsers.add(p)
            autoAds.forEach { (n, a) -> found(SyncInstance(n, a)) }
        }
        override fun stop() { mine?.let { browsers.remove(it) }; mine = null }
    }
}

// Local network only: the tests never reach the internet (no tailcat, APP-PROTOCOL.md "Over tailcat").
// deadMs: a link's thread pings between messages, and a slow CI runner can spend over a
// second on one (the first reconcile makes the decoy), so a link lasts 5 s without a frame.
val fast = EngineConfig(helloTimeoutMs = 5_000, pingMs = 300, deadMs = 5_000, bindAddress = InetAddress.getLoopbackAddress(), autoYieldMs = 300,
    tailcat = false)

/** A phone with the real engine, used as its app uses it: one approval per scan or Unlock. */
class Phone(val name: String, net: LocalNet) {
    val identity = softIdentity()
    val store = MemoryStore()
    /** The phone's quick key: usable only for 3 s after [approve], like the keystore's. */
    val key = SoftwareDeviceKey.ephemeral()
    val vaults = Vaults(store, key)
    val quick = QuickTier(vaults, key, authWindowMs = 3_000, publicKey = { key.publicKey })
    val qrs = LinkedBlockingQueue<String>()
    val addQrs = LinkedBlockingQueue<Pair<Int, String>>()
    /** Setup as host: the codes it showed. */
    val setupQrs = LinkedBlockingQueue<String>()
    /** Export emergency key, host: the codes it showed, by step. */
    val emergencyQrs = LinkedBlockingQueue<Pair<Int, String>>()
    @Volatile var unlockingWith: String? = null
    /** "SSH keys for two devices will stop working": how often it was asked; it answers Continue. */
    @Volatile var rootAsks = 0
    val engine: Engine
    @Volatile var vault: VaultSession? = null
    @Volatile var link: Link? = null
    /** Share host: who it was asked about ("Share with <name>?"). */
    val shareAsks = LinkedBlockingQueue<String>()
    /** Share guest: how many times it was asked "Get shared logins?". */
    @Volatile var shareApprovals = 0
    /** How many times it was asked for its approval at all. */
    @Volatile var approvals = 0
    /** Automatic sync, as the Android app runs it (started by the test): what it told the app. */
    @Volatile var deviceSynced = 0
    @Volatile var memberUpdated = 0
    val autoLinks = java.util.concurrent.CopyOnWriteArrayList<Link>()
    fun liveAutoLinks() = autoLinks.filter { it.linked }
    val auto = AutoSync(identity, vaults, net.syncAdvertiser(), net.syncBrowser(), name, object : AutoSyncListener {
        override fun onLink(link: Link) { autoLinks.add(link) }
        override fun onDeviceSynced(atMs: Long) { deviceSynced++ }
        override fun onMemberUpdated(atMs: Long) { memberUpdated++ }
    }, fast, { key.publicKey })

    init {
        vaults.ensureSlots()
        lateinit var self: Engine
        engine = Engine(identity, vaults, net.finder, net.advertiser(), name, object : EngineListener {
            // As the Android app: the approval when the package arrives.
            override fun onShareAsk(name: String) { shareAsks.put(name) }
            override fun onShareApproval() { shareApprovals++; approve(); self.approveShare(true) }
            override fun onQr(qr: String) { qrs.put(qr) }
            override fun onAddQr(step: Int, qr: String) { addQrs.put(step to qr) }
            override fun onSetupQr(step: Int, devices: Int, qr: String) { setupQrs.put(qr) }
            override fun onEmergencyQr(step: Int, qr: String) { emergencyQrs.put(step to qr) }
            override fun onUnlocking(peerName: String) { unlockingWith = peerName }
            override fun onRootLossAsk(): Boolean { rootAsks++; self.answerRootLoss(true); return true }
        }, fast, quick = quick, deviceKey = { key.publicKey })
        self = engine
    }

    /** Show share code on the unlocked phone; the code arrives in [qrs], the question in [shareAsks]. */
    fun hostShare() = async { it.hostShare(vault!!) }
    /** A scanned share code (no approval before: the engine asks when the package arrives). */
    fun joinShare(qr: String) = async { it.joinShare(qr) }
    /** Get on the locked home: one approval, one lookup; then the rebuild of what arrived, which follows the answer. */
    fun get(site: String) = run { approve(); quick.find(site).also { quick.settled() } }
    /** Add on the locked home. */
    fun addLocked(site: String, username: String, password: String) = run { approve(); quick.saveLocked(site, username, password) }

    fun approve() { approvals++; key.authorize(3_000); quick.approved() }

    /** A scanned code: one approval, what its name finds here, then the engine's answer. */
    fun scan(text: String) = async { val s = readScan(text); approve(); it.answer(s, vaults.locate(s.vaultName)) }
    /** Unlock: the typed name, one approval, then host the code. */
    fun host(vaultName: String) = async { approve(); it.host(vaults.locate(vaultName)) }
    /** Export emergency key as host: [passphrase] null for a picture. The codes arrive in [emergencyQrs]. */
    fun exportKey(vaultName: String, passphrase: String?) = async { approve(); it.exportEmergencyKey(vaults.locate(vaultName), passphrase) }
    /** Add vault as host ("Setup", or "Setup with two devices" for [devices] 2). The codes arrive in [setupQrs]. */
    fun hostSetup(vaultName: String, devices: Int) = async { approve(); it.hostSetup(vaults.locate(vaultName), devices) }
    /** Add device as host. */
    fun addDevice(vaultName: String) = async { approve(); it.addDevice(vaults.locate(vaultName)) }

    private fun async(body: (Engine) -> Outcome): LinkedBlockingQueue<Outcome> {
        val q = LinkedBlockingQueue<Outcome>()
        thread(name = "phone-$name", isDaemon = true) { q.put(try { body(engine) } catch (e: Throwable) { Outcome.Failed("threw $e") }) }
        return q
    }

    /** What the phone app does with an Unlocked outcome. */
    fun adopt(o: Outcome): Boolean {
        val u = o as? Outcome.Unlocked ?: return false
        vault = u.vault
        link = u.link
        u.vault.listeners.add(object : VaultSession.Listener {
            override fun onContents(contents: VaultContents) { quick.noteEntries(u.vault.vaultBytes, contents.entries); quick.rebuildIfApproved() }
        })
        u.link.start()
        // As the app: automatic sync hosts this vault now (if the test started it).
        auto.setUnlocked(u.vault, u.link)
        return true
    }

    fun lock() { if (vault != null) auto.setUnlocked(null); link?.bye(); vault?.lock(); quick.locked(); link = null; vault = null }
    fun entries(): List<Entry> = vault?.contents?.entries ?: emptyList()
}

/** The picture key's test picture: gallery picture 1 at 1024 x 768 (the app makes the gallery's at 2048 x 1536). */
const val TEST_PICTURE_W = 1024
const val TEST_PICTURE_H = 768

/** Gallery picture [index] at the test size, as an image file in [dir]: what Upload a picture reads. */
fun galleryFile(dir: Path, index: Int = 1): Path {
    val rgba = uniffi.vulti_ffi.emergencyGalleryPicture(index.toUInt(), TEST_PICTURE_W.toUInt(), TEST_PICTURE_H.toUInt())
    val file = dir.resolve("gallery-$index.png")
    javax.imageio.ImageIO.write(EmergencyImages.image(rgba, TEST_PICTURE_W, TEST_PICTURE_H), "png", file.toFile())
    return file
}

/** [key] hidden in gallery picture [index] at the test size, as the picture screen makes it. */
fun hidden(key: uniffi.vulti_ffi.HiddenPicture, index: Int = 1): uniffi.vulti_ffi.MarkedPicture =
    key.hide(uniffi.vulti_ffi.emergencyGalleryPicture(index.toUInt(), TEST_PICTURE_W.toUInt(), TEST_PICTURE_H.toUInt()),
        TEST_PICTURE_W.toUInt(), TEST_PICTURE_H.toUInt())

/** [key] hidden in a gallery picture, read back as a key. */
fun keyIn(key: uniffi.vulti_ffi.HiddenPicture, index: Int = 1): uniffi.vulti_ffi.EmergencyKey =
    hidden(key, index).let { m -> uniffi.vulti_ffi.EmergencyKey.fromPicture(m.rgba, m.width, m.height) }

/** [key] hidden in a gallery picture, saved as Save to Files saves it, in [dir]. */
fun pictureFile(dir: Path, key: uniffi.vulti_ffi.HiddenPicture, index: Int = 1): Path {
    val m = hidden(key, index)
    val file = Files.createTempFile(dir, "picture", ".png")
    Files.write(file, EmergencyImages.png(EmergencyImages.image(m.rgba, m.width.toInt(), m.height.toInt())))
    return file
}

fun <T> LinkedBlockingQueue<T>.next(seconds: Long = 30): T = poll(seconds, TimeUnit.SECONDS) ?: error("timed out waiting")

fun eventually(timeoutMs: Long = 15_000, cond: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (cond()) return true
        Thread.sleep(20)
    }
    return cond()
}

/** A desktop: the real model on a development platform in a temporary folder. */
class Desk(net: LocalNet, val name: String = "Test PC", val dir: Path = Files.createTempDirectory("vd"),
           browser: Boolean = false, val now: java.util.concurrent.atomic.AtomicLong = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis()),
           sharedDir: Path? = null, accounts: com.vulti.desktop.platform.Accounts? = null,
           /** The breach check's range fetch: never the network in a test. */
           breachFetch: (String) -> String = { "" }) {
    val platform = if (accounts != null) DevPlatform(dir, sharedDir, name, accounts) else DevPlatform(dir, sharedDir, devName = name)
    /** What Open site and Change password on site opened. */
    val opened = java.util.concurrent.CopyOnWriteArrayList<String>()
    val model = DesktopModel(platform, ModelConfig(
        finder = net.finder, advertiser = { net.advertiser() }, engine = fast,
        browserBridge = browser, registerBrowsers = false, firstContentsMs = 1_000, clipboardClearMs = 300, autoBackupMs = 300,
        // The tests talk to the browser socket themselves, not through the relay (whose path CI sets).
        relay = { null },
        clock = { now.get() }, trash = { Files.deleteIfExists(it); true },
        syncAdvertiser = { net.syncAdvertiser() }, syncBrowser = { net.syncBrowser() },
        breachFetch = breachFetch, openUrl = { opened.add(it) },
    ))
    val state get() = model.state.value

    init {
        model.start(); await("home") { it.screen is Screen.Home }
    }

    /** Waits for a state that [ok] accepts; fails with [what] and the screen it got. */
    fun await(what: String, timeoutMs: Long = 20_000, ok: (UiState) -> Boolean): UiState {
        if (!eventually(timeoutMs) { ok(state) }) error("$what: timed out on ${state.screen} (error ${state.error}, form ${state.formError})")
        return state
    }

    inline fun <reified S : Screen> screen(what: String, timeoutMs: Long = 20_000, crossinline ok: (S) -> Boolean = { true }): S =
        await(what, timeoutMs) { val s = it.screen; s is S && ok(s) }.screen as S

    /** Lock, back on the locked home. */
    fun lock() { model.lock(); screen<Screen.Home>("locked") }

    /** "+", a login saved from the form; its detail opens. */
    fun add(site: String, username: String = "u", password: String = "p", notes: String = "") {
        model.saveEntry(null, site, username, password, notes, true, null)
        await("saved $site") { s -> val shown = s.screen as? Screen.Detail; shown != null && s.entries.any { it.id == shown.id && it.host == site } }
    }

    fun close() { model.close(); platform.deviceKey.revoke() }
}

/** The tests' desktops and phones on one [net], closed after each test, and the flows most of them share. */
abstract class LoopbackHarness {
    protected val net = LocalNet()
    protected val desks = mutableListOf<Desk>()
    protected val phones = mutableListOf<Phone>()

    protected fun desk(name: String = "Test PC", on: LocalNet = net, breachFetch: (String) -> String = { "" }) =
        Desk(on, name, breachFetch = breachFetch).also { desks += it }
    protected fun phone(name: String, on: LocalNet = net) = Phone(name, on).also { phones += it }

    @AfterTest fun tearDown() {
        phones.forEach { it.auto.stop(); it.lock() }
        desks.forEach { it.close() }
    }

    /** Unlock, the name, "No vault on this device", Create vault, phone 1 and phone 2 scan. The desktop ends unlocked. */
    protected fun setup(d: Desk, a: Phone, b: Phone, name: String = "home") {
        d.model.startUnlock()
        d.screen<Screen.VaultName>("vault name")
        d.model.unlock(name)
        d.screen<Screen.NoVault>("no vault")
        assertFalse(d.model.matchesTypedName("hom"))
        assertTrue(d.model.matchesTypedName(name.uppercase()))
        d.model.createVault(name, twoDevices = false)
        val first = d.screen<Screen.ShowCode>("phone 1 code") { it.title == "Scan with your second device" }
        // Phone 1 reads the code from a picture of it, as a camera would:
        // drawn under its vulti.org link, and taken as it is read.
        val read = QrCodes.decode(QrCodes.image(QrCodes.matrix(first.qr)))
        assertEquals("https://vulti.org/c#${first.qr}", read)
        val qa = a.scan(read!!)
        val second = d.screen<Screen.ShowCode>("phone 2 code") { it.title == "Scan with your third device" }
        val qb = b.scan(second.qr)
        // Three devices: each phone opens the vault too, with the desktop's partial from `done`.
        for ((q, n) in listOf(qa to 1, qb to 2)) {
            val done = q.next()
            assertTrue(done is Outcome.SetupDone, "phone $n set up")
            assertNotNull(done.vault, "phone $n opened the vault at the end of setup")
            assertNull(done.emergency)
            done.vault!!.lock()
        }
        val s = d.await("unlocked after setup") { it.screen == Screen.VaultList && it.ready }
        assertTrue(s.unlocked)
        assertTrue(s.hasMain)
        assertEquals(1, s.deviceId)
        assertEquals(name, s.vaultName)
        assertNull(s.linkedTo)
        // The setup's `names`: the desktop keeps each phone's name.
        assertEquals(listOf(a.name, b.name), s.devices.filter { !it.isThis }.map { it.name })
        d.model.closeHelp()
    }

    /** A desktop and two phones with the vault "home", the desktop unlocked. */
    protected fun newVault(d: Desk = desk()): Triple<Desk, Phone, Phone> {
        val a = phone("Phone A"); val b = phone("Phone B")
        setup(d, a, b)
        return Triple(d, a, b)
    }

    /** The desktop hosts the unlock with [name]; [p] scans. Both end unlocked and linked. */
    protected fun unlockHosted(d: Desk, p: Phone, name: String = "home") {
        d.model.startUnlock()
        d.screen<Screen.VaultName>("vault name")
        d.model.unlock(name)
        val code = d.screen<Screen.ShowCode>("unlock code") { it.title == "Scan with your other device" }
        val q = p.scan(code.qr)
        assertTrue(p.adopt(q.next()), "phone unlocked")
        d.await("linked") { it.screen == Screen.VaultList && it.linkedTo == p.name && it.ready }
        assertEquals(d.name, p.unlockingWith)
    }

    /** [p] hosts the unlock; the desktop scans. */
    protected fun unlockScanned(d: Desk, p: Phone, name: String = "home") {
        val q = p.host(name)
        val qr = p.qrs.next()
        d.model.startScan()
        d.screen<Screen.Scan>("scan")
        d.model.scanned(qr)
        assertTrue(p.adopt(q.next()), "phone unlocked as host")
        d.await("linked as guest") { it.screen == Screen.VaultList && it.linkedTo == p.name && it.ready }
    }

    protected fun lockBoth(d: Desk, p: Phone) {
        d.lock()
        assertTrue(eventually { p.link?.linked != true }, "the phone's link ended")
        p.lock()
    }

    /**
     * The vault a phone's run opened at its end (APP-PROTOCOL.md "Ending
     * unlocked"), locked here so the test goes on from a locked phone as
     * before. True if there was one.
     */
    protected fun lockOpened(o: Outcome): Boolean {
        val v = when (o) {
            is Outcome.Added -> o.vault
            is Outcome.AddedDevice -> o.vault
            is Outcome.AddedHere -> o.vault
            is Outcome.Renamed -> o.vault
            is Outcome.EmergencyKeyMade -> o.vault
            is Outcome.EmergencyPictureMade -> o.vault
            else -> null
        }
        v?.lock()
        return v != null
    }

    protected fun login(entries: List<Entry>, host: String) = entries.firstOrNull { it.host == host && !it.deleted }
}

/**
 * Other accounts on one computer, in one test process: every file in the
 * shared folder is really this process's, so who made each one is kept here
 * (apple/Harness/ShareTest.swift's TestOwners). A test sets the owner of a
 * file it plants with [set].
 */
class TestOwners {
    private val table = ConcurrentHashMap<Path, Long>()
    fun set(p: Path, uid: Long) { table[p.toAbsolutePath().normalize()] = uid }
    fun of(p: Path): Long? = table[p.toAbsolutePath().normalize()]

    /** Account [uid], named by [names] (the system's full names). */
    fun account(uid: Long, names: Map<Long, String>): com.vulti.desktop.platform.Accounts = object : com.vulti.desktop.platform.Accounts {
        private val real = com.vulti.desktop.platform.dev.PosixAccounts()
        override val currentUid = uid
        override fun name(uid: Long) = names[uid]
        override fun ownerOf(path: Path): Long? = if (Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) of(path) ?: real.ownerOf(path) else null
        override fun makeSharedDir(path: Path) {
            if (Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            path.parent?.let { if (!Files.exists(it, java.nio.file.LinkOption.NOFOLLOW_LINKS)) makeSharedDir(it) }
            Files.createDirectory(path)
            Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"))
            set(path, uid)
        }
        override fun makeSharedFile(path: Path, data: ByteArray) {
            real.makeSharedFile(path, data)
            set(path, uid)
        }
    }
}
