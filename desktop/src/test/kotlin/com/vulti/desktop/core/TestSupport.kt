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

    init {
        vaults.ensureSlots()
        engine = Engine(identity, vaults, net.finder, net.advertiser(), name, object : EngineListener {
            override fun onQr(qr: String) { qrs.put(qr) }
            override fun onAddQr(step: Int, qr: String) { addQrs.put(step to qr) }
            override fun onRenaming(newName: String) { renaming = newName }
            override fun onAdding(hostName: String) { adding = true }
            override fun onUnlocking(peerName: String) { unlockingWith = peerName }
        }, fast)
    }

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
           browser: Boolean = false, val now: java.util.concurrent.atomic.AtomicLong = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())) {
    val platform = DevPlatform(dir, devName = name)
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
