// Reaching the vault's other devices from anywhere over tailcat
// (APP-PROTOCOL.md "Over tailcat (second choice)"): a JNA binding to
// libtailcat's C API (tailcat.h, ABI 1), the device's one tailcat identity,
// a server that listens inside the tunnel while the app hosts something, and
// dialing a port at another device's address. tailcat only carries bytes:
// a connection here is a [Transport] under the same [FrameConnection] and
// the same pinned Vulti session as a local one.
//
// When the library does not load, [Tailcat.available] is false, nothing has
// an address, nothing is dialed and nothing is shown: everything works as on
// the local network alone.
//
// Plain Kotlin and JNA (no Android classes): the Android app, the desktop app
// and the JVM engine test use it unchanged.
package com.vulti.engine

import com.sun.jna.IntegerType
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** size_t. */
class SizeT @JvmOverloads constructor(value: Long = 0) : IntegerType(Native.SIZE_T_SIZE, value, true) {
    override fun toByte(): Byte = toLong().toByte()
    override fun toShort(): Short = toLong().toShort()
}

/** libtailcat's C API, as tailcat.h declares it. Handles are uint64; ports uint16 (passed as their bits). */
@Suppress("FunctionName")
internal interface TcLib : Library {
    fun tc_abi_version(): Int
    fun tc_token_new(timeoutNs: Long, out: LongByReference, error: PointerByReference?): Int
    fun tc_token_cancel(token: Long, error: PointerByReference?): Int
    fun tc_close(resource: Long, error: PointerByReference?): Int
    fun tc_free(allocation: Pointer?)
    fun tc_client_new(configJson: String, out: LongByReference, error: PointerByReference?): Int
    fun tc_server_new(configJson: String, out: LongByReference, error: PointerByReference?): Int
    fun tc_client_dial(client: Long, token: Long, port: Short, network: Int, out: LongByReference, error: PointerByReference?): Int
    fun tc_server_start(server: Long, token: Long, error: PointerByReference?): Int
    fun tc_server_listen(server: Long, token: Long, port: Short, network: Int, out: LongByReference, error: PointerByReference?): Int
    fun tc_listener_accept(listener: Long, token: Long, out: LongByReference, error: PointerByReference?): Int
    fun tc_conn_read(conn: Long, token: Long, buffer: Pointer, capacity: SizeT, count: Pointer, error: PointerByReference?): Int
    fun tc_conn_write(conn: Long, token: Long, buffer: Pointer, length: SizeT, count: Pointer, error: PointerByReference?): Int
    fun tc_conn_close_write(conn: Long, token: Long, error: PointerByReference?): Int
    fun tc_info(resource: Long, token: Long, out: PointerByReference, error: PointerByReference?): Int
    fun tc_client_disco_ping(client: Long, token: Long, out: PointerByReference, error: PointerByReference?): Int
    fun tc_key_generate(out: PointerByReference, error: PointerByReference?): Int
}

/** A tailcat call that failed: [status] is the TC_* code. The text never holds a secret (libtailcat's rule). */
class TailcatException(val status: Int, message: String) : SocketException("tailcat: $message")

object Tailcat {
    /** Inside the tunnel: QR sessions (`pair`, `unlock`, `reshare`; the guest speaks first). */
    /** A share code with an address in it is `qrWithTailcat` under this fixed name: the vault's own name is not for the other person. */
    const val SHARE_NAME = "share"
    const val QR_PORT = 47823
    /** Inside the tunnel: automatic sync (the host speaks first). */
    const val SYNC_PORT = 47824
    /** A dial is given up after this long. */
    const val DIAL_TIMEOUT_MS = 10_000L
    /** A dial's next try (after tailcat's own 10 s wait for an answer) only with at least this much of its time left. */
    const val DIAL_RETRY_LEFT_MS = 2_000L
    /**
     * The relay map: empty is tailcat's default (the relays it runs, `tailcat.dev/derpmap.json`).
     * One constant, so a relay of our own can replace it.
     */
    const val DERP_MAP_URL = ""
    /**
     * The relay map [nearestRelay] reads when [DERP_MAP_URL] is empty: tailcat's
     * own default map (its `DefaultDERPMapURL`), the relays it runs for this.
     * Not Tailscale's general relay map.
     */
    const val DEFAULT_RELAY_MAP_URL = "https://tailcat.dev/derpmap.json"
    /** A measured choice of relay is used again for this long. */
    private const val RELAY_FRESH_MS = 60 * 60_000L

    private val relayLock = Any()
    private var relay: Map<*, *>? = null
    private var relayAt = 0L

    /**
     * The relay region (a DERPRegion as the map has it) that answers an HTTPS
     * request soonest from here, or null (no map, or none answered: tailcat
     * then chooses). Measured here because tailcat's own choice needs UDP, and
     * on a network without it settles on its first relay, however far. Every
     * region is tried at the same time; the answer is used again for an hour.
     */
    fun nearestRelay(): Map<*, *>? {
        synchronized(relayLock) { relay?.let { if (System.currentTimeMillis() - relayAt < RELAY_FRESH_MS) return it } }
        val regions = try {
            val c = java.net.URL(DERP_MAP_URL.ifEmpty { DEFAULT_RELAY_MAP_URL }).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 4_000; c.readTimeout = 4_000
            try {
                val text = c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
                ((Json.parse(text) as? Map<*, *>)?.get("Regions") as? Map<*, *>)?.values?.filterIsInstance<Map<*, *>>().orEmpty()
            } finally { c.disconnect() }
        } catch (_: Exception) { return null }
        val results = java.util.concurrent.ConcurrentHashMap<Map<*, *>, Long>()
        val threads = regions.filter { it["Avoid"] != true }.mapNotNull { region ->
            val host = (region["Nodes"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
                .firstNotNullOfOrNull { (it["HostName"] as? String)?.takeIf { h -> h.isNotEmpty() } } ?: return@mapNotNull null
            kotlin.concurrent.thread(name = "tailcat-relay", isDaemon = true) {
                // An HTTPS request on a connection already open (the first one opens it; the JVM keeps it
                // for the next): one round trip to the relay itself. The time a bare TCP connection takes
                // says nothing on a network that answers connections itself (every relay then seems 5 ms away).
                fun ask(): Boolean = try {
                    val c = java.net.URL("https://$host/derp/probe").openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 4_000; c.readTimeout = 4_000
                    val ok = c.responseCode == 200
                    try { c.inputStream.use { it.readBytes() } } catch (_: Exception) {}
                    ok
                } catch (_: Exception) { false }
                if (!ask()) return@thread
                var best = Long.MAX_VALUE
                repeat(2) {
                    val t0 = System.nanoTime()
                    if (ask()) best = minOf(best, (System.nanoTime() - t0) / 1_000_000)
                }
                if (best != Long.MAX_VALUE) results[region] = best
            }
        }
        threads.forEach { try { it.join(14_000) } catch (_: InterruptedException) {} }
        val nearest = results.entries.minByOrNull { it.value } ?: return null
        System.err.println("[vulti] tailcat: nearest relay takes ${nearest.value} ms")
        synchronized(relayLock) { relay = nearest.key; relayAt = System.currentTimeMillis() }
        return nearest.key
    }

    internal const val OK = 0
    internal const val TIMEOUT = 3
    internal const val CANCELLED = 4
    internal const val EOF = 6
    internal const val TCP = 1
    internal const val NO_CANCEL = 0L

    /** Tests: as if the library were absent. */
    @Volatile var disabled = false

    private val loaded: TcLib? by lazy {
        try {
            Native.load("tailcat", TcLib::class.java).takeIf { it.tc_abi_version() == 1 }
        } catch (t: Throwable) { null }
    }

    /** The library loaded (and is ABI 1). */
    val available: Boolean get() = !disabled && loaded != null

    internal val lib: TcLib get() = loaded ?: throw TailcatException(5, "not loaded")

    /** A received address: a string of 1 to 600 characters starting `tc`, else null. */
    fun parse(any: Any?): String? = (any as? String)?.takeIf { it.length in 1..600 && it.startsWith("tc") }

    /** Received addresses by device id (1 to 3), the valid ones only. */
    fun parseAll(any: Any?): Map<Int, String> = (any as? Map<*, *>).orEmpty().mapNotNull { (k, v) ->
        (k as? String)?.toIntOrNull()?.takeIf { it in 1..3 }?.let { id -> parse(v)?.let { id to it } }
    }.toMap()

    /** As a `tcs` field. */
    fun wire(tcs: Map<Int, String>): Map<String, String> = tcs.toSortedMap().mapKeys { it.key.toString() }

    /**
     * Received stamps (`tcs_at`): by device id (1 to 3), when that device
     * started using the address beside it (Unix seconds, by its own clock).
     */
    fun parseAt(any: Any?): Map<Int, Long> = (any as? Map<*, *>).orEmpty().mapNotNull { (k, v) ->
        (k as? String)?.toIntOrNull()?.takeIf { it in 1..3 }?.let { id ->
            (v as? Number)?.takeIf { it !is Double }?.toLong()?.takeIf { it > 0 }?.let { id to it }
        }
    }.toMap()

    /** As a `tcs_at` field: the stamps of [tcs]'s addresses that have one. */
    fun wireAt(tcs: Map<Int, String>, at: Map<Int, Long>): Map<String, Long> =
        at.filter { (id, t) -> id in tcs.keys && t > 0 }.toSortedMap().mapKeys { it.key.toString() }

    /** `tcs` and `tcs_at` for [tcs] (none: nothing). */
    fun fields(tcs: Map<Int, String>, at: Map<Int, Long>): Map<String, Any?> =
        if (tcs.isEmpty()) emptyMap()
        else mapOf("tcs" to wire(tcs)) + wireAt(tcs, at).let { if (it.isEmpty()) emptyMap() else mapOf("tcs_at" to it) }

    /**
     * [heard] addresses (stamped [heardAt]) into [known] ([knownAt]), for
     * the ids [keep] allows: one replaces a known address only when stamped
     * later (an unstamped one, from an older app, only fills a gap), so a
     * stale copy never undoes a newer one. Null when nothing changed.
     */
    fun merge(known: Map<Int, String>, knownAt: Map<Int, Long>, heard: Map<Int, String>, heardAt: Map<Int, Long>,
              keep: (Int) -> Boolean): Pair<Map<Int, String>, Map<Int, Long>>? {
        val tcs = known.toMutableMap(); val at = knownAt.toMutableMap()
        for ((id, tc) in heard) {
            if (!keep(id)) continue
            val h = heardAt[id] ?: 0L
            if (id in tcs && h <= (at[id] ?: 0L)) continue
            tcs[id] = tc
            if (h > 0) at[id] = h else at.remove(id)
        }
        return if (tcs == known && at == knownAt) null else tcs to at
    }

    /**
     * Device [id]'s own address [tc] as it sent it ([at]: its `tc_at`; 0:
     * an older app, so now): it is the current one, whatever is known.
     */
    fun direct(known: Map<Int, String>, knownAt: Map<Int, Long>, id: Int, tc: String, at: Long): Pair<Map<Int, String>, Map<Int, Long>>? {
        if (known[id] == tc && (at <= 0 || knownAt[id] == at)) return null
        val stamp = if (at > 0) at else maxOf(nowSeconds(), (knownAt[id] ?: 0L) + 1)
        return known + (id to tc) to knownAt + (id to stamp)
    }

    /** Runs [f] with an error slot; returns the status and the error text (released with tc_free). */
    internal inline fun call(f: (PointerByReference) -> Int): Pair<Int, String?> {
        val err = PointerByReference()
        val status = f(err)
        val p = err.value
        val text = if (p != null) try { p.getString(0, "UTF-8") } finally { lib.tc_free(p) } else null
        return status to text
    }

    internal inline fun check(what: String, f: (PointerByReference) -> Int) {
        val (status, text) = call(f)
        if (status != OK) throw TailcatException(status, text ?: "$what failed ($status)")
    }

    /** A string the library returned through [out]: copied, then released. */
    internal fun take(out: PointerByReference): String? {
        val p = out.value ?: return null
        return try { p.getString(0, "UTF-8") } finally { lib.tc_free(p) }
    }

    internal fun close(handle: Long) {
        if (handle == 0L) return
        try { call { lib.tc_close(handle, it) } } catch (_: Throwable) {}
    }

    /** A token with a deadline [ms] from now. */
    internal fun token(ms: Long): Long {
        val out = LongByReference()
        check("token") { lib.tc_token_new(ms * 1_000_000L, out, it) }
        return out.value
    }

    /**
     * Whether [client]'s connection goes direct (true) or through a relay,
     * asked of tailcat within [ms]; null with no answer. The same ping has
     * tailcat look for a direct path.
     */
    internal fun direct(client: Long, ms: Long = 5_000): Boolean? {
        val t = try { token(ms) } catch (_: Throwable) { return null }
        return try {
            val out = PointerByReference()
            val (status, _) = call { lib.tc_client_disco_ping(client, t, out, it) }
            val text = take(out)
            if (status != 0 || text == null) null else !(Json.parseObject(text)["endpoint"] as? String).isNullOrEmpty()
        } catch (_: Throwable) { null } finally { close(t) }
    }

    internal fun info(handle: Long): JsonObject {
        val out = PointerByReference()
        check("info") { lib.tc_info(handle, NO_CANCEL, out, it) }
        return Json.parseObject(take(out) ?: "{}")
    }
}

/**
 * One connection inside the tunnel. Reads and writes may run at once (one
 * each), as for a socket. Closing it also closes [owner] (the client that
 * dialed it), which owns it.
 */
internal val ROUTE_CHECKS_MS = listOf(1_000L, 3_000L, 6_000L)
internal const val ROUTE_EVERY_MS = 15_000L

internal class TailcatConnection(
    private val handle: Long,
    private val owner: Long = 0L,
    /** Runs once, after the connection is closed. */
    private val onClose: () -> Unit = {},
) : Transport {
    override val viaTailcat: Boolean get() = true
    /** Only the dialer can ask tailcat how the connection goes; the accepting side has the dialer's word, from its `ping`s. */
    @Volatile private var route: Boolean? = null
    override val direct: Boolean? get() = route
    override val tellsRoute: Boolean get() = owner != 0L
    override fun told(direct: Boolean) { if (owner == 0L) route = direct }
    private val closed = AtomicBoolean(false)
    @Volatile private var readTimeoutMs = 0
    private val readLock = Any()
    private val writeLock = Any()
    private val readBuf = Memory(16_384)
    private val writeBuf = Memory(16_384)

    init {
        // The dialer asks for as long as the connection lives: soon after the dial, when the direct
        // path is usually found, then now and then.
        if (owner != 0L) kotlin.concurrent.thread(name = "vulti-tailcat-path", isDaemon = true) {
            var n = 0
            while (!closed.get()) {
                try { Thread.sleep(ROUTE_CHECKS_MS.getOrElse(n) { ROUTE_EVERY_MS }) } catch (_: InterruptedException) { return@thread }
                n++
                if (closed.get()) return@thread
                val now = Tailcat.direct(owner) ?: continue
                if (now != route) System.err.println("[vulti] net: tailcat path: " + if (now) "direct" else "relay")
                route = now
            }
        }
    }
    private val readCount = Memory(Native.SIZE_T_SIZE.toLong())
    private val writeCount = Memory(Native.SIZE_T_SIZE.toLong())
    private var eof = false

    private fun count(m: Memory): Int = (if (Native.SIZE_T_SIZE == 8) m.getLong(0) else m.getInt(0).toLong() and 0xffffffffL).toInt()

    private fun fail(status: Int, text: String?): Nothing {
        if (status == Tailcat.TIMEOUT) throw SocketTimeoutException("tailcat: read timed out")
        throw TailcatException(status, text ?: "connection ($status)")
    }

    private fun read(b: ByteArray, off: Int, len: Int): Int {
        synchronized(readLock) {
            if (len == 0) return 0
            if (eof) return -1
            if (closed.get()) throw SocketException("closed")
            val timeout = readTimeoutMs
            val token = if (timeout > 0) Tailcat.token(timeout.toLong()) else Tailcat.NO_CANCEL
            try {
                while (true) {
                    val (status, text) = Tailcat.call {
                        Tailcat.lib.tc_conn_read(handle, token, readBuf, SizeT(minOf(len, 16_384).toLong()), readCount, it)
                    }
                    val n = count(readCount)
                    if (n > 0) {
                        readBuf.read(0, b, off, n)
                        if (status == Tailcat.EOF) eof = true
                        return n
                    }
                    if (status == Tailcat.EOF) { eof = true; return -1 }
                    if (status != Tailcat.OK) fail(status, text)
                }
            } finally {
                if (token != Tailcat.NO_CANCEL) Tailcat.close(token)
            }
        }
    }

    private fun write(b: ByteArray, off: Int, len: Int) = synchronized(writeLock) {
        var at = off
        val end = off + len
        while (at < end) {
            if (closed.get()) throw SocketException("closed")
            val chunk = minOf(end - at, 16_384)
            writeBuf.write(0, b, at, chunk)
            var sent = 0
            while (sent < chunk) {
                val (status, text) = Tailcat.call {
                    Tailcat.lib.tc_conn_write(handle, Tailcat.NO_CANCEL, writeBuf.share(sent.toLong()), SizeT((chunk - sent).toLong()), writeCount, it)
                }
                sent += count(writeCount)
                if (status != Tailcat.OK) throw TailcatException(status, text ?: "write ($status)")
            }
            at += chunk
        }
    }

    override val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int = this@TailcatConnection.read(b, off, len)
        override fun close() = this@TailcatConnection.close()
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = this@TailcatConnection.write(b, off, len)
        override fun close() = this@TailcatConnection.close()
    }

    override fun setReadTimeout(ms: Int) { readTimeoutMs = ms }

    override fun shutdownOutput() {
        if (closed.get()) return
        Tailcat.check("close write") { Tailcat.lib.tc_conn_close_write(handle, Tailcat.NO_CANCEL, it) }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Interrupts a blocked read or write and waits for it.
        Tailcat.close(handle)
        Tailcat.close(owner)
        try { onClose() } catch (_: Throwable) {}
    }
}

/**
 * What a device keeps of its tailcat identity: in its own files, never in a
 * vault and never synced (DeviceStore.loadTailcat). `{"v":1,"private_key":
 * "...","preshared_key":"...","address":"tc..."}`; the address is the one the
 * server last started with, so a device has it before its server is up.
 */
internal class TailcatIdentity(val privateKey: String, val presharedKey: String, val address: String?, val at: Long = 0,
                               /** The device's iroh identity (`iroh_key`, 32 bytes in base64), once it has used iroh (Iroh.kt). */
                               val irohKey: ByteArray? = null) {
    fun toBytes(): ByteArray = Json.write(LinkedHashMap<String, Any?>().apply {
        put("v", 1); put("private_key", privateKey); put("preshared_key", presharedKey)
        if (address != null) put("address", address)
        if (at > 0) put("at", at)
        if (irohKey != null) put("iroh_key", java.util.Base64.getEncoder().encodeToString(irohKey))
    }).toByteArray(Charsets.UTF_8)

    /** The same keys at [address], used since [at]. */
    fun at(address: String?, at: Long) = TailcatIdentity(privateKey, presharedKey, address, at, irohKey)

    companion object {
        fun fromBytes(bytes: ByteArray?): TailcatIdentity? = try {
            val j = Json.parseObject(String(bytes ?: return null, Charsets.UTF_8))
            if ((j["v"] as? Number)?.toInt() != 1) null
            else TailcatIdentity(j["private_key"] as String, j["preshared_key"] as String, Tailcat.parse(j["address"]),
                (j["at"] as? Number)?.toLong()?.takeIf { it > 0 } ?: 0L,
                (j["iroh_key"] as? String)?.let { try { java.util.Base64.getDecoder().decode(it) } catch (_: Exception) { null } }?.takeIf { it.size == 32 })
        } catch (e: Exception) { null }

        fun generate(): TailcatIdentity {
            val out = PointerByReference()
            Tailcat.check("key") { Tailcat.lib.tc_key_generate(out, it) }
            val j = Json.parseObject(Tailcat.take(out) ?: throw TailcatException(5, "no key"))
            return TailcatIdentity(j["private_key"] as String, j["preshared_key"] as String, null)
        }
    }
}

/**
 * Tests only: the engine test's network lab (android/engine-test/NetLabTests.kt),
 * an in-memory network in place of tailcat and iroh between simulated
 * devices, offline, with latency, bandwidth, silence and cuts. Never set in
 * the apps.
 */
interface TailcatLab {
    /** [node] is up: its address ("tc..."), or null when it has no network. */
    fun join(node: TailcatNode): String?
    fun leave(node: TailcatNode)
    /**
     * A connection from [node] to [port] at [address], handed to the node
     * there by [TailcatNode.labAccepted]; null as a failed dial (after
     * [timeoutMs] when nothing answers, sooner once [cancelled]).
     */
    fun dial(node: TailcatNode, address: String, port: Int, timeoutMs: Long, cancelled: () -> Boolean): FrameConnection?
}

/**
 * This device on tailcat: its one identity, kept in [files]; its server,
 * started while something is hosted (and once at first use, to learn the
 * address) and closed when nothing has been hosted for [idleMs]; and dialing
 * other devices. One per device store ([of]).
 *
 * With iroh on trial (Iroh.kt) it is this device on iroh as well: the
 * endpoint is up whenever the server is, the address it gives out has the
 * iroh one inside, and a dial to such an address goes both ways at once.
 */
class TailcatNode private constructor(private val files: TailcatStore, private val idleMs: Long = 30_000,
                                      /** Tests only ([TailcatLab]): null in the apps. */
                                      val lab: TailcatLab? = null) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN") private val lock = Object()
    private var identity: TailcatIdentity? = null
    private var server = 0L
    private var starting = false
    /** Starts of the server tried so far. */
    private var starts = 0
    /** iroh beside tailcat: as the device's switch was when this node was made. */
    private val useIroh = lab == null && Iroh.enabled
    /** The iroh endpoint while it is up. */
    private var vn: IrohNode? = null
    /** Dials over iroh under way and dialed connections still open: the endpoint stays up for them. */
    private var vnOut = 0
    /** Per port: the listener and who gets its connections (the latest to ask). */
    private val ports = HashMap<Int, Port>()
    private var idleSince = 0L

    private inner class Port(val port: Int) {
        val handlers = ArrayList<(FrameConnection) -> Unit>()
        var listener = 0L
        var opening = false
    }

    private fun identity(): TailcatIdentity = synchronized(lock) {
        identity ?: (TailcatIdentity.fromBytes(files.loadTailcat()) ?: TailcatIdentity.generate().also { files.saveTailcat(it.toBytes()) })
            // An address kept from before stamps: stamped now, once.
            .let { if (it.address != null && it.at == 0L) it.at(it.address, nowSeconds()).also { u -> try { files.saveTailcat(u.toBytes()) } catch (_: Exception) {} } else it }
            .also { identity = it }
    }

    /** With a [lab]: the address it gave this node, and when (Unix seconds). Under [lock]. */
    private var labAddress: String? = null
    private var labAt = 0L

    /** With a [lab]: on its network (joined now if not yet); null while this device has no network there. */
    private fun labJoin(lab: TailcatLab): String? = synchronized(lock) {
        labAddress ?: lab.join(this)?.also { labAddress = it; labAt = nowSeconds() }
    }

    /** A connection the [lab] brings in on [port]: handled as one tailcat accepted. */
    fun labAccepted(conn: FrameConnection, port: Int) {
        val handler = synchronized(lock) { ports[port]?.handlers?.lastOrNull() }
        if (handler == null) { conn.close(); return }
        thread(name = "lab-conn", isDaemon = true) { try { handler(conn) } catch (_: Throwable) { conn.close() } }
    }

    /** This device's address, as last learned; null before its server has ever started. Never logged or shown. */
    fun address(): String? = if (lab != null) labJoin(lab) else try { refreshIroh(); identity().address } catch (e: Exception) { null }

    /** [address] has everything this device gives out: with iroh on, the iroh address inside. */
    private fun complete(address: String?): Boolean = address != null && (!useIroh || Iroh.split(address).second != null)

    /** The address the device gives out is [address] from now on (stamped, when it is new). Under [lock]. */
    private fun publish(address: String?) {
        val id = identity()
        if (address == null || address == id.address) return
        // A new address (another relay, as the device moved; iroh's joining it): stamped, so the newer one wins wherever it is passed on.
        val updated = id.at(address, nowSeconds())
        identity = updated
        try { files.saveTailcat(updated.toBytes()) } catch (_: Exception) {}
        lock.notifyAll()
    }

    /** While the server is up: the iroh address as it is now (it comes a moment after a start, and changes with the relay) goes into the address. */
    private fun refreshIroh() {
        val n = synchronized(lock) { if (server == 0L) null else vn?.takeIf { it.hold() } } ?: return
        try {
            val now = n.address(0) ?: return
            synchronized(lock) {
                val tc = Iroh.split(identity().address ?: return).first ?: return
                publish(Tailcat.parse(Iroh.join(tc, now)))
            }
        } catch (_: Throwable) {} finally { n.release() }
    }

    /** When this device started using [address] (Unix seconds), its `tc_at`; 0 with no address. */
    fun addressAt(): Long = if (lab != null) synchronized(lock) { if (labAddress == null) 0L else labAt } else try { identity().let { if (it.address == null) 0L else it.at } } catch (e: Exception) { 0L }

    /** [address], waiting up to [waitMs] for a first start when there is none yet. */
    fun address(waitMs: Long): String? {
        if (lab != null) return labJoin(lab)
        address()?.let { if (complete(it)) return it }
        // An address without its iroh part (kept from before the trial) waits for one start, no longer.
        val before = synchronized(lock) { if (server != 0L && !starting) return address(); starts }
        warm()
        val end = System.currentTimeMillis() + waitMs
        synchronized(lock) {
            while (!complete(identity?.address) && starts == before && System.currentTimeMillis() < end) lock.wait(maxOf(1, end - System.currentTimeMillis()))
        }
        return address()
    }

    /** Learn the address now, in the background, if it is not known yet (the app's start). */
    fun prewarm() {
        if (lab != null) { labJoin(lab); return }
        if (complete(address())) return
        warm()
    }

    private fun warm() {
        thread(name = "tailcat-start", isDaemon = true) { try { started(); idleLater() } catch (_: Throwable) {} }
    }

    // ---- iroh beside tailcat ----

    private fun irohKey(): ByteArray = synchronized(lock) {
        val id = identity()
        id.irohKey ?: IrohNode.newKey().also { key ->
            val updated = TailcatIdentity(id.privateKey, id.presharedKey, id.address, id.at, key)
            identity = updated
            try { files.saveTailcat(updated.toBytes()) } catch (_: Exception) {}
        }
    }

    /**
     * This device's iroh endpoint, started now if needed (it binds its
     * sockets; its relay follows); null with iroh off or when it cannot
     * start. Held for the caller, who releases it.
     */
    private fun iroh(): IrohNode? {
        if (!useIroh) return null
        synchronized(lock) {
            vn?.let { if (it.hold()) return it }
            val n = try { IrohNode.start(irohKey()) } catch (_: Throwable) { null } ?: return null
            vn = n
            for ((kind, port) in listOf(Iroh.KIND_QR to Tailcat.QR_PORT, Iroh.KIND_SYNC to Tailcat.SYNC_PORT)) {
                n.hold()
                thread(name = "iroh-accept", isDaemon = true) { try { accept(n, kind, port) } catch (_: Throwable) {} finally { n.release() } }
            }
            n.hold()
            return n
        }
    }

    /** Connections of [kind] that come over iroh go where [port]'s over tailcat do, until the endpoint closes. */
    private fun accept(n: IrohNode, kind: Byte, port: Int) {
        while (!n.closed) {
            val conn = n.accept(kind, 60_000) ?: continue
            val handler = synchronized(lock) { ports[port]?.handlers?.lastOrNull()?.also { live++ } }
            n.hold()
            val transport = IrohConnection(conn, n, onClose = {
                if (handler != null) {
                    val idle = synchronized(lock) { live--; live == 0 && ports.isEmpty() }
                    if (idle) idleLater()
                }
            })
            if (handler == null) { transport.close(); continue }
            thread(name = "iroh-conn", isDaemon = true) {
                val c = FrameConnection(transport)
                try { handler(c) } catch (_: Throwable) { c.close() }
            }
        }
    }

    /** A dial over iroh ended, or its connection closed. */
    private fun irohDone() {
        val idle = synchronized(lock) { --vnOut == 0 && ports.isEmpty() && live == 0 }
        if (idle) idleLater()
    }

    /** The device's network changed, or the app is in front again: the iroh endpoint checks its sockets and relay at once. */
    fun networkChanged() {
        val n = synchronized(lock) { vn?.takeIf { it.hold() } } ?: return
        thread(name = "iroh-network", isDaemon = true) { try { n.networkChanged() } catch (_: Throwable) {} finally { n.release() } }
    }

    /** Tests: the device goes away now (its server and its endpoint close). */
    internal fun stop() {
        if (lab != null) { lab.leave(this); synchronized(lock) { labAddress = null; labAt = 0L }; return }
        val (h, n) = synchronized(lock) { (server.also { server = 0L }) to (vn.also { vn = null }) }
        Tailcat.close(h)
        n?.let { it.close(); it.release() }
    }

    /** The running server, started now if needed (blocks: relay bootstrap takes about 2 s). 0 when it cannot start. */
    private fun started(): Long {
        synchronized(lock) {
            while (starting) lock.wait()
            if (server != 0L) return server
            starting = true
        }
        var h = 0L
        // The iroh endpoint first: its relay connects while tailcat's does.
        val n = iroh()
        try {
            val id = identity()
            val config = LinkedHashMap<String, Any?>().apply {
                put("key", id.privateKey); put("preshared_key", id.presharedKey)
                if (Tailcat.DERP_MAP_URL.isNotEmpty()) put("derp_map_url", Tailcat.DERP_MAP_URL)
                // The nearest relay as measured here; without one tailcat chooses.
                Tailcat.nearestRelay()?.let { put("region", it) }
            }
            val out = LongByReference()
            Tailcat.check("server") { Tailcat.lib.tc_server_new(Json.write(config), out, it) }
            h = out.value
            val token = Tailcat.token(20_000)
            try { Tailcat.check("start") { Tailcat.lib.tc_server_start(h, token, it) } } finally { Tailcat.close(token) }
            val address = Tailcat.parse(Tailcat.info(h)["address"])
            // The iroh address goes inside the tailcat one; one that is not there yet joins it later ([refreshIroh]).
            val vnAddress = try { n?.address(Iroh.EXTRA_WAIT_MS) } catch (_: Throwable) { null }
            synchronized(lock) {
                server = h
                publish(Tailcat.parse(Iroh.join(address, vnAddress)) ?: address)
            }
            return h
        } catch (e: Throwable) {
            Tailcat.close(h)
            return 0L
        } finally {
            n?.release()
            synchronized(lock) { starting = false; starts++; lock.notifyAll() }
        }
    }

    /**
     * Connections to [port] inside the tunnel go to [handle] (each on a thread
     * of its own) until the result is closed. The server starts in the
     * background. A second handler for the same port takes its connections
     * until it is closed.
     */
    fun serve(port: Int, handle: (FrameConnection) -> Unit): AutoCloseable {
        val p: Port
        synchronized(lock) {
            p = ports.getOrPut(port) { Port(port) }
            p.handlers.add(handle)
            // In the lab nothing listens: its connections come by [labAccepted].
            if (lab == null && p.listener == 0L && !p.opening) {
                p.opening = true
                thread(name = "tailcat-listen", isDaemon = true) { open(p) }
            }
        }
        val done = AtomicBoolean(false)
        return AutoCloseable {
            if (!done.compareAndSet(false, true)) return@AutoCloseable
            val stop: Long
            synchronized(lock) {
                p.handlers.remove(handle)
                if (p.handlers.isNotEmpty() || p.opening) return@AutoCloseable
                stop = p.listener
                p.listener = 0L
                ports.remove(port)
            }
            Tailcat.close(stop)
            idleLater()
        }
    }

    private fun open(p: Port) {
        val srv = started()
        var listener = 0L
        if (srv != 0L) {
            try {
                val out = LongByReference()
                val token = Tailcat.token(20_000)
                try { Tailcat.check("listen") { Tailcat.lib.tc_server_listen(srv, token, p.port.toShort(), Tailcat.TCP, out, it) } }
                finally { Tailcat.close(token) }
                listener = out.value
            } catch (_: Throwable) {}
        }
        val keep = synchronized(lock) {
            p.opening = false
            if (p.handlers.isEmpty() || (listener == 0L && vn == null)) { ports.remove(p.port); false }
            else { p.listener = listener; true }
        }
        if (!keep) { Tailcat.close(listener); idleLater(); return }
        // No tailcat listener, but iroh is up: the port's handlers get its connections.
        if (listener == 0L) return
        while (true) {
            val out = LongByReference()
            val status = try {
                Tailcat.call { Tailcat.lib.tc_listener_accept(listener, Tailcat.NO_CANCEL, out, it) }.first
            } catch (_: Throwable) { Tailcat.CANCELLED + 100 }
            if (status != Tailcat.OK) {
                if (status == Tailcat.TIMEOUT || status == Tailcat.CANCELLED) continue
                break // closed: nobody hosts this port now
            }
            val conn = out.value
            val handler = synchronized(lock) { p.handlers.lastOrNull().takeIf { p.listener == listener }?.also { live++ } }
            if (handler == null) { Tailcat.close(conn); continue }
            thread(name = "tailcat-conn", isDaemon = true) {
                // An accepted connection lives only as long as the server: it stays up until this one closes.
                val c = FrameConnection(TailcatConnection(conn, onClose = {
                    val idle = synchronized(lock) { live--; live == 0 && ports.isEmpty() }
                    if (idle) idleLater()
                }))
                try { handler(c) } catch (_: Throwable) { c.close() }
            }
        }
    }

    /** Accepted connections still open (a link from a QR unlock outlives its listener). */
    private var live = 0

    /**
     * Close the server once nothing has been hosted, and no accepted
     * connection has been open, for [idleMs] (it keeps a relay connection, so
     * a radio, busy).
     */
    private fun idleLater() {
        val since = System.nanoTime()
        synchronized(lock) { idleSince = since }
        thread(name = "tailcat-idle", isDaemon = true) {
            Thread.sleep(idleMs)
            val (h, n) = synchronized(lock) {
                if (idleSince != since || ports.isNotEmpty() || live > 0 || vnOut > 0 || starting || (server == 0L && vn == null)) return@thread
                (server.also { server = 0L }) to (vn.also { vn = null })
            }
            Tailcat.close(h)
            n?.let { it.close(); it.release() }
        }
    }

    /**
     * Dial [port] at [address]; null on any failure (no route, refused, timed
     * out after [timeoutMs]). [dial] can be cancelled from another thread.
     *
     * An address with an iroh one inside is dialed both ways at once: the
     * first to connect is the connection; the other is closed, after up to
     * [Iroh.RACE_GRACE_MS] to connect too, only to be counted ([NetTrial]).
     */
    inner class Dial(private val address: String, private val port: Int, private val timeoutMs: Long = Tailcat.DIAL_TIMEOUT_MS) {
        @Volatile private var token = 0L
        @Volatile private var cancelled = false
        /** One of the two connected: the other is left to end by itself. */
        @Volatile private var won = false
        /** The iroh dial's cancel while it runs. Under this. */
        private var vnCancel: com.sun.jna.Pointer? = null

        fun run(): FrameConnection? {
            if (cancelled) return null
            if (lab != null) return lab.dial(this@TailcatNode, address, port, timeoutMs) { cancelled }
            if (!useIroh) return viaTailcat(address)
            val (tc, vnAddress) = Iroh.split(address)
            val kind = Iroh.kind(port)
            val n = if (vnAddress != null && kind != null) iroh() else null
            if (n == null || vnAddress == null || kind == null) return viaTailcat(tc ?: return null)
            if (tc == null) return viaIroh(n, vnAddress, kind)
            return both(tc, n, vnAddress, kind)
        }

        private fun both(tc: String, n: IrohNode, vnAddress: String, kind: Byte): FrameConnection? {
            val t0 = System.currentTimeMillis()
            val results = java.util.concurrent.LinkedBlockingQueue<Pair<NetTrial.Way, FrameConnection?>>()
            thread(name = "vulti-dial-tailcat", isDaemon = true) { results.put(NetTrial.Way.TAILCAT to try { viaTailcat(tc) } catch (_: Throwable) { null }) }
            thread(name = "vulti-dial-iroh", isDaemon = true) { results.put(NetTrial.Way.IROH to try { viaIroh(n, vnAddress, kind) } catch (_: Throwable) { null }) }
            val a = results.take()
            val b = if (a.second == null) results.take() else null
            val winner = b ?: a
            val conn = winner.second
            if (conn == null) {
                // Neither got through (or its caller stopped it): the other device is away, which
                // says nothing of either way. Nothing is counted.
                return null
            }
            won = true
            NetTrial.count(winner.first, NetTrial.Outcome.FIRST)
            System.err.println("[vulti] net: ${winner.first.key} connected first, ${System.currentTimeMillis() - t0} ms")
            if (b != null) {
                NetTrial.count(a.first, NetTrial.Outcome.FAILED)
                System.err.println("[vulti] net: ${a.first.key} failed")
                return conn
            }
            val other = if (winner.first == NetTrial.Way.IROH) NetTrial.Way.TAILCAT else NetTrial.Way.IROH
            thread(name = "vulti-dial-other", isDaemon = true) {
                val r = results.poll(Iroh.RACE_GRACE_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                val outcome = when {
                    r == null -> NetTrial.Outcome.LATE
                    r.second != null -> NetTrial.Outcome.ALSO
                    else -> NetTrial.Outcome.FAILED
                }
                NetTrial.count(other, outcome)
                System.err.println("[vulti] net: ${other.key} " + when (outcome) {
                    NetTrial.Outcome.ALSO -> "also connected, ${System.currentTimeMillis() - t0} ms"
                    NetTrial.Outcome.LATE -> "too slow"
                    else -> "failed"
                })
                if (r == null) { stop(); results.poll(60, java.util.concurrent.TimeUnit.SECONDS)?.second?.close() }
                else r.second?.close()
            }
            return conn
        }

        /** Over iroh alone. [n] is held for this dial: the connection keeps it, a failure lets it go. */
        private fun viaIroh(n: IrohNode, vnAddress: String, kind: Byte): FrameConnection? {
            synchronized(lock) { vnOut++ }
            var conn: com.sun.jna.Pointer? = null
            try {
                val c = synchronized(this) { if (cancelled) null else Iroh.lib.vn_cancel_new().also { vnCancel = it } }
                try {
                    if (!cancelled) conn = n.dial(vnAddress, kind, timeoutMs.toInt(), c)
                } finally {
                    synchronized(this) { vnCancel = null; if (c != null) Iroh.lib.vn_cancel_free(c) }
                }
            } catch (_: Throwable) {}
            val got = conn
            if (got == null) {
                // Never the address.
                System.err.println("[vulti] iroh: dial failed")
                n.release()
                irohDone()
                return null
            }
            return FrameConnection(IrohConnection(got, n, onClose = { irohDone() }))
        }

        /** Over tailcat alone, as before iroh. */
        private fun viaTailcat(address: String): FrameConnection? {
            if (cancelled) return null
            var client = 0L
            val t = try { Tailcat.token(timeoutMs) } catch (_: Throwable) { return null }
            token = t
            if (cancelled) { Tailcat.close(t); return null }
            try {
                val config = LinkedHashMap<String, Any?>().apply {
                    put("address", address)
                    if (Tailcat.DERP_MAP_URL.isNotEmpty()) put("derp_map_url", Tailcat.DERP_MAP_URL)
                }
                val out = LongByReference()
                Tailcat.check("client") { Tailcat.lib.tc_client_new(Json.write(config), out, it) }
                client = out.value
                val conn = LongByReference()
                // tailcat waits 10 s for the host's answer whatever the time given. The relay
                // connection that a first try opened stays up in this client, so on a slow network
                // (a plane's: a second or more a round trip) the next try on it can get through.
                val end = System.currentTimeMillis() + timeoutMs
                while (true) {
                    try {
                        Tailcat.check("dial") { Tailcat.lib.tc_client_dial(client, t, port.toShort(), Tailcat.TCP, conn, it) }
                        break
                    } catch (e: TailcatException) {
                        if (e.status != Tailcat.TIMEOUT || cancelled || System.currentTimeMillis() > end - Tailcat.DIAL_RETRY_LEFT_MS) throw e
                        System.err.println("[vulti] tailcat: no answer yet; trying again")
                    }
                }
                return FrameConnection(TailcatConnection(conn.value, owner = client)).also { client = 0L }
            } catch (e: Throwable) {
                // The reason, never the address.
                System.err.println("[vulti] tailcat: dial failed (${e::class.java.simpleName}: ${(e.message ?: "").replace(address, "<address>")})")
                return null
            } finally {
                token = 0L
                Tailcat.close(t)
                Tailcat.close(client)
            }
        }

        /** Stops the dial; after one of the two has connected, the other is left to be counted. */
        fun cancel() {
            if (won) return
            stop()
        }

        private fun stop() {
            cancelled = true
            val t = token
            if (t != 0L) try { Tailcat.call { Tailcat.lib.tc_token_cancel(t, it) } } catch (_: Throwable) {}
            synchronized(this) { vnCancel?.let { try { Iroh.lib.vn_cancel(it) } catch (_: Throwable) {} } }
        }
    }

    fun dial(address: String, port: Int, timeoutMs: Long = Tailcat.DIAL_TIMEOUT_MS): FrameConnection? = Dial(address, port, timeoutMs).run()

    companion object {
        private val nodes = java.util.WeakHashMap<TailcatStore, TailcatNode>()

        /** The node of the device whose files are [files]; null when the library is not there. */
        fun of(files: TailcatStore): TailcatNode? {
            synchronized(nodes) { nodes[files]?.let { if (it.lab != null) return it } }
            if (!Tailcat.available) return null
            return synchronized(nodes) { nodes.getOrPut(files) { TailcatNode(files) } }
        }

        /** Tests only: the node of the device whose files are [files] is on [lab]'s network, with or without the library. */
        fun forLab(files: TailcatStore, lab: TailcatLab): TailcatNode =
            (if (files is DeviceStore) files.device else files).let { d -> synchronized(nodes) { TailcatNode(d, lab = lab).also { nodes[d] = it } } }

        /** The device's network changed, or the app is in front again: every node's iroh endpoint is told (the Android app; iroh does not watch the network there). */
        fun networkChanged() {
            val all = synchronized(nodes) { nodes.values.toList() }
            all.forEach { try { it.networkChanged() } catch (_: Throwable) {} }
        }
    }
}
