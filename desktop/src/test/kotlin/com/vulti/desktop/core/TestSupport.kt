// What the desktop core's tests share: software keys and an in-memory store
// for the phones, a local network on loopback, a phone running the real
// Android engine (com.vulti.engine) the way its app does, and a desktop model
// on a DevPlatform in a temporary folder.
package com.vulti.desktop.core

import com.vulti.desktop.platform.dev.DevPlatform
import com.vulti.engine.Advertiser
import com.vulti.engine.DeviceStore
import com.vulti.engine.Engine
import com.vulti.engine.EngineConfig
import com.vulti.engine.EngineListener
import com.vulti.engine.HubCandidate
import com.vulti.engine.HubFinder
import com.vulti.engine.Link
import com.vulti.engine.Outcome
import com.vulti.engine.QuickTier
import com.vulti.engine.VaultSession
import com.vulti.engine.Vaults
import com.vulti.engine.readScan
import uniffi.vulti_ffi.DeviceKeyProvider
import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.IdentityKeyProvider
import uniffi.vulti_ffi.VaultContents
import uniffi.vulti_ffi.VultiException
import java.math.BigInteger
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.KeyAgreement
import kotlin.concurrent.thread

fun fixed32(n: BigInteger): ByteArray {
    val raw = n.toByteArray()
    return ByteArray(32).also { out -> val take = minOf(raw.size, 32); raw.copyInto(out, 32 - take, raw.size - take, raw.size) }
}

private fun newPair() = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
private fun x963(pub: ECPublicKey) = byteArrayOf(4) + fixed32(pub.w.affineX) + fixed32(pub.w.affineY)

class SoftwareIdentity : IdentityKeyProvider {
    private val pair = newPair()
    private val pub = x963(pair.public as ECPublicKey)
    override fun publicKey() = pub.copyOf()
    override fun sign(message: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(pair.private); update(message); sign() }
}

/** The phone's quick key: usable only for [windowMs] after [authenticate], like the keystore's. */
class WindowKey(private val windowMs: Long) : DeviceKeyProvider {
    private val pair = newPair()
    @Volatile var authorizedUntil = 0L
    /** The public half (X9.63): what a share package is sealed to. */
    val publicKey: ByteArray = x963(pair.public as ECPublicKey)
    fun authenticate() { authorizedUntil = System.currentTimeMillis() + windowMs }
    override fun ecdh(peerPublicKey: ByteArray): ByteArray {
        if (System.currentTimeMillis() > authorizedUntil) throw VultiException.DeviceKey("user not authenticated")
        return KeyAgreement.getInstance("ECDH").run {
            init(pair.private); doPhase(com.vulti.desktop.platform.dev.SoftKeys.fromX963(peerPublicKey), true); generateSecret()
        }
    }
}

/** A phone's files, in memory: opaque blobs by tag, as the real ones. */
class MemoryStore : DeviceStore {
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
    override fun loadMain() = main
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
    @Synchronized override fun inbox(): Map<String, ByteArray> = items.toMap()
    @Synchronized override fun addInbox(item: ByteArray) { items["item${next++}"] = item }
    @Synchronized override fun removeInbox(id: String) { items.remove(id) }
    override fun hasBlob(id: String) = blobs.containsKey(id)
    override fun readBlob(id: String) = blobs[id]
    override fun writeBlob(id: String, blob: ByteArray) { blobs[id] = blob }
    override fun deleteBlob(id: String) { blobs.remove(id) }
    override fun deleteAllBlobs() { blobs.clear() }
}

/** The local network: every advertised host, found by every device. */
class LocalNet {
    val advertised = ConcurrentHashMap<String, InetSocketAddress>()
    val finder = HubFinder { advertised.map { (n, a) -> HubCandidate(n, a) } }
    fun advertiser(): Advertiser = object : Advertiser {
        var mine: String? = null
        override fun start(name: String, port: Int) { mine = name; advertised[name] = InetSocketAddress(InetAddress.getLoopbackAddress(), port) }
        override fun stop() { mine?.let { advertised.remove(it) } }
    }
}

val fast = EngineConfig(helloTimeoutMs = 5_000, pingMs = 300, deadMs = 1_200, bindAddress = InetAddress.getLoopbackAddress())

/** A phone with the real engine, used as its app uses it: one approval per scan or Unlock. */
class Phone(val name: String, net: LocalNet) {
    val identity = SoftwareIdentity()
    val store = MemoryStore()
    val key = WindowKey(windowMs = 3_000)
    val vaults = Vaults(store, key)
    val quick = QuickTier(vaults, key, authWindowMs = 3_000)
    val qrs = LinkedBlockingQueue<String>()
    val addQrs = LinkedBlockingQueue<Pair<Int, String>>()
    @Volatile var renaming: String? = null
    @Volatile var adding = false
    @Volatile var unlockingWith: String? = null
    val engine: Engine
    @Volatile var vault: VaultSession? = null
    @Volatile var link: Link? = null
    /** Share host: who it was asked about ("Share with <name>?"). */
    val shareAsks = LinkedBlockingQueue<String>()
    /** Share guest: how many times it was asked "Get shared logins?". */
    @Volatile var shareApprovals = 0

    init {
        vaults.ensureSlots()
        lateinit var self: Engine
        engine = Engine(identity, vaults, net.finder, net.advertiser(), name, object : EngineListener {
            // As the Android app: the approval when the package arrives.
            override fun onShareAsk(name: String) { shareAsks.put(name) }
            override fun onShareApproval() { shareApprovals++; approve(); self.approveShare(true) }
            override fun onQr(qr: String) { qrs.put(qr) }
            override fun onAddQr(step: Int, qr: String) { addQrs.put(step to qr) }
            override fun onRenaming(newName: String) { renaming = newName }
            override fun onAdding(hostName: String) { adding = true }
            override fun onUnlocking(peerName: String) { unlockingWith = peerName }
        }, fast, quick = quick, deviceKey = { key.publicKey })
        self = engine
    }

    /** Show share code on the unlocked phone; the code arrives in [qrs], the question in [shareAsks]. */
    fun hostShare() = async { it.hostShare(vault!!) }
    /** A scanned share code (no approval before: the engine asks when the package arrives). */
    fun joinShare(qr: String) = async { it.joinShare(qr) }
    /** Get on the locked home: one approval, one lookup. */
    fun get(site: String) = run { approve(); quick.find(site) }
    /** Add on the locked home. */
    fun addLocked(site: String, username: String, password: String) = run { approve(); quick.saveLocked(site, username, password) }

    fun approve() { key.authenticate(); quick.approved() }

    /** A scanned code: one approval, what its name finds here, then the engine's answer. */
    fun scan(text: String) = async { val s = readScan(text); approve(); it.answer(s, vaults.locate(s.vaultName)) }
    /** Unlock: the typed name, one approval, then host the code. */
    fun host(vaultName: String) = async { approve(); it.host(vaults.locate(vaultName)) }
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
        return true
    }

    fun lock() { link?.bye(); vault?.lock(); quick.locked(); link = null; vault = null }
    fun entries(): List<Entry> = vault?.contents?.entries ?: emptyList()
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
           sharedDir: Path? = null, accounts: com.vulti.desktop.platform.Accounts? = null) {
    val platform = if (accounts != null) DevPlatform(dir, sharedDir, name, accounts) else DevPlatform(dir, sharedDir, devName = name)
    val model = DesktopModel(platform, ModelConfig(
        finder = net.finder, advertiser = { net.advertiser() }, engine = fast,
        browserBridge = browser, registerBrowsers = false, firstContentsMs = 1_000, clipboardClearMs = 300,
        clock = { now.get() }, trash = { Files.deleteIfExists(it); true },
    ))
    val state get() = model.state.value

    init { model.start(); await("home") { it.screen is Screen.Home } }

    /** Waits for a state that [ok] accepts; fails with [what] and the screen it got. */
    fun await(what: String, timeoutMs: Long = 20_000, ok: (UiState) -> Boolean): UiState {
        if (!eventually(timeoutMs) { ok(state) }) error("$what: timed out on ${state.screen} (error ${state.error}, form ${state.formError})")
        return state
    }

    inline fun <reified S : Screen> screen(what: String, timeoutMs: Long = 20_000, crossinline ok: (S) -> Boolean = { true }): S =
        await(what, timeoutMs) { val s = it.screen; s is S && ok(s) }.screen as S

    fun close() { model.close(); platform.deviceKey.revoke() }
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
