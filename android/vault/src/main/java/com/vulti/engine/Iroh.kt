// On trial beside tailcat (APP-PROTOCOL.md "Over iroh"): the same "from
// anywhere" connections over iroh (crates/vulti-net; scripts/build-vulti-net.sh
// builds libvulti_net). A device listens on both and dials both at once;
// whichever connects first is the connection ([TailcatNode.Dial]), so one of
// the two failing costs nothing.
//
// A device's iroh address starts `vn`. It is given out inside the device's
// tailcat address ([Iroh.join]), which tailcat itself reads as before: so it
// travels in the same places (`tc`, `tcs`, the QR), and an app without iroh
// dials the tailcat part and never notices.
//
// As with tailcat, iroh only carries bytes: the frames and the pinned Vulti
// session are the same, and nothing is trusted because it came this way. No
// address lookup is used: nothing is published to or asked of iroh's name
// servers; a device is dialed only at the address it gave itself.
//
// When the library does not load, [Iroh.available] is false and everything
// works over tailcat alone. Plain Kotlin and JNA, as Tailcat.kt.
package com.vulti.engine

import com.sun.jna.IntegerType
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** ssize_t. */
class SSizeT @JvmOverloads constructor(value: Long = 0) : IntegerType(Native.SIZE_T_SIZE, value, false) {
    override fun toByte(): Byte = toLong().toByte()
    override fun toShort(): Short = toLong().toShort()
}

/** libvulti_net's C API, as vulti_net.h declares it. A C `bool` is a byte here (0: false). */
@Suppress("FunctionName")
internal interface VnLib : Library {
    fun vn_key_generate(out32: ByteArray)
    fun vn_node_start(key32: ByteArray, relayOnly: Byte): Pointer?
    fun vn_node_address(node: Pointer, waitMs: Int): Pointer?
    fun vn_node_dial(node: Pointer, address: String, kind: Byte, waitMs: Int, cancel: Pointer?): Pointer?
    fun vn_node_accept(node: Pointer, kind: Byte, waitMs: Int): Pointer?
    fun vn_node_network_changed(node: Pointer)
    fun vn_node_close(node: Pointer)
    fun vn_node_is_closed(node: Pointer): Byte
    fun vn_node_free(node: Pointer)
    fun vn_conn_read(conn: Pointer, buf: Pointer, len: SizeT, waitMs: Int): SSizeT
    fun vn_conn_write(conn: Pointer, data: Pointer, len: SizeT): Byte
    fun vn_conn_close_write(conn: Pointer)
    fun vn_conn_close(conn: Pointer)
    fun vn_conn_is_direct(conn: Pointer): Byte
    fun vn_conn_free(conn: Pointer)
    fun vn_cancel_new(): Pointer?
    fun vn_cancel(cancel: Pointer)
    fun vn_cancel_free(cancel: Pointer)
    fun vn_string_free(s: Pointer)
}

/**
 * Android only: gives the library the app's context, which it needs to read
 * the current network's name servers (crates/vulti-net/src/android.rs).
 * Found by name from the library: keep the name and the package.
 */
object IrohJni {
    @JvmStatic external fun init(context: Any): Boolean
}

object Iroh {
    /** Every iroh address starts with this. */
    const val PREFIX = "vn"
    /** The two kinds of connection: where tailcat has a port, iroh has a protocol name. */
    const val KIND_QR: Byte = 0
    const val KIND_SYNC: Byte = 1
    /** An address that has its tailcat part waits this much longer for the iroh one at a start; later than that it gains it when it is there. */
    const val EXTRA_WAIT_MS = 1_500
    /** An endpoint's relay is waited for this long after that. */
    const val START_WAIT_MS = 20_000
    /** After one dial of the two connects, the other has this long to connect too, to be counted. */
    const val RACE_GRACE_MS = 4_000L

    /**
     * The device's switch ("Use iroh as well as tailcat"; its own setting,
     * read when the app starts, before the first node): set, this device uses
     * tailcat alone, as before the trial.
     */
    @Volatile var off = false
    /** Tests: as if the library were absent. */
    @Volatile var disabled = false

    private val loaded: VnLib? by lazy {
        try { Native.load("vulti_net", VnLib::class.java) } catch (t: Throwable) { null }
    }

    /** The library loaded. */
    val available: Boolean get() = !disabled && loaded != null
    /** This device uses iroh as well as tailcat (a node reads it when it is made). */
    val enabled: Boolean get() = available && !off

    internal val lib: VnLib get() = loaded ?: throw SocketException("iroh: not loaded")

    /**
     * Android: once, when the app starts, with its application context. A
     * failure only means iroh asks public name servers.
     */
    fun androidInit(context: Any) {
        try {
            System.loadLibrary("vulti_net")
            IrohJni.init(context)
        } catch (_: Throwable) {}
    }

    /** The kind of connection that tailcat [port] is, or null. */
    fun kind(port: Int): Byte? = when (port) {
        Tailcat.QR_PORT -> KIND_QR
        Tailcat.SYNC_PORT -> KIND_SYNC
        else -> null
    }

    // ---- one address for both ----

    /**
     * The CBOR key the iroh address has inside a tailcat address: the text
     * "vn". A tailcat address is `tc` and the base64url of a CBOR map with
     * text keys; tailcat's parser passes over a key it does not know.
     */
    private val KEY = byteArrayOf(0x62, 0x76, 0x6e)

    private fun header(count: Int): ByteArray = when {
        count < 24 -> byteArrayOf((0x60 + count).toByte())
        count < 256 -> byteArrayOf(0x78, count.toByte())
        else -> byteArrayOf(0x79, (count shr 8).toByte(), (count and 0xff).toByte())
    }

    /**
     * The address a device gives out: the tailcat one with the iroh one
     * inside it; with only one of the two, that one; null with neither.
     */
    fun join(tailcat: String?, iroh: String?): String? {
        val tc = tailcat ?: return iroh
        val text = iroh?.toByteArray(Charsets.UTF_8) ?: return tc
        if (text.size !in 3..400 || !iroh.startsWith(PREFIX)) return tc
        val plain = split(tc).first ?: return tc
        val bytes = decode(plain) ?: return tc
        val first = bytes.firstOrNull()?.let { it.toInt() and 0xff } ?: return tc
        if (first !in 0xA0..0xB6) return tc
        // One more pair in the map, added at its end.
        val out = bytes + KEY + header(text.size) + text
        out[0] = (first + 1).toByte()
        val joined = "tc" + encode(out)
        return if (joined.length <= 600) joined else tc
    }

    /**
     * The two addresses in [address] (tailcat, iroh): a bare `vn` one is the
     * iroh address; a `tc` one is the tailcat address without the iroh one
     * that may be inside it, and that one.
     */
    fun split(address: String): Pair<String?, String?> {
        if (address.startsWith(PREFIX)) return null to address
        if (!address.startsWith("tc")) return null to null
        val bytes = decode(address) ?: return address to null
        val first = bytes.firstOrNull()?.let { it.toInt() and 0xff } ?: return address to null
        if (first !in 0xA1..0xB7) return address to null
        // `join` puts the pair last, so the text runs to the end: find the
        // length whose header and key sit right before it.
        for (count in 3..minOf(400, bytes.size)) {
            val start = bytes.size - count
            val mark = KEY + header(count)
            if (start <= mark.size) break
            if (!bytes.copyOfRange(start - mark.size, start).contentEquals(mark)) continue
            val vn = try { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes, start, count)).toString() } catch (_: Exception) { continue }
            if (!vn.startsWith(PREFIX)) continue
            val plain = bytes.copyOfRange(0, start - mark.size)
            plain[0] = (first - 1).toByte()
            return ("tc" + encode(plain)) to vn
        }
        return address to null
    }

    /** The bytes of a tailcat address (after `tc`: base64url, no padding). */
    private fun decode(tc: String): ByteArray? = try { Base64.getUrlDecoder().decode(tc.substring(2).trimEnd('=')) } catch (_: Exception) { null }

    private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/**
 * The trial's count, on this device only: for each dial that tried both
 * ways, which connected first and what became of the other. Shown in
 * Settings. Numbers only: no address, name or time.
 */
object NetTrial {
    enum class Way(val key: String) { TAILCAT("tailcat"), IROH("iroh") }
    /**
     * [FIRST]: connected first. [ALSO]: connected within the grace after the
     * other. [LATE]: still not connected when the grace ended. [FAILED]: its
     * dial failed in a race the other won. A dial neither way got through
     * (the other device is away) is not counted at all. Kept under "lost":
     * the "failed" of the first trial builds counted those too.
     */
    enum class Outcome(val key: String) { FIRST("first"), ALSO("also"), LATE("late"), FAILED("lost") }

    /** Where the numbers are kept: the app gives one that lasts (its settings); without one they last as long as the process. */
    interface Counts {
        fun get(key: String): Int
        fun add(key: String)
        fun clear(keys: List<String>)
    }

    private class InMemory : Counts {
        private val map = HashMap<String, Int>()
        @Synchronized override fun get(key: String): Int = map[key] ?: 0
        @Synchronized override fun add(key: String) { map[key] = (map[key] ?: 0) + 1 }
        @Synchronized override fun clear(keys: List<String>) { keys.forEach { map.remove(it) } }
    }

    @Volatile var counts: Counts = InMemory()

    private fun key(way: Way, outcome: Outcome) = "net.trial.${way.key}.${outcome.key}"

    fun count(way: Way, outcome: Outcome) { try { counts.add(key(way, outcome)) } catch (_: Exception) {} }

    fun counted(way: Way, outcome: Outcome): Int = try { counts.get(key(way, outcome)) } catch (_: Exception) { 0 }

    fun reset() { try { counts.clear(Way.values().flatMap { w -> Outcome.values().map { key(w, it) } }) } catch (_: Exception) {} }

    /** One line for [way], as Settings shows it. */
    fun line(way: Way): String =
        "${way.key}: first ${counted(way, Outcome.FIRST)}, also connected ${counted(way, Outcome.ALSO)}, " +
            "too slow ${counted(way, Outcome.LATE)}, failed ${counted(way, Outcome.FAILED)}"
}

/**
 * One device's iroh endpoint. The library's node is freed when its last
 * holder lets go: the device's [TailcatNode], each accept thread, each dial
 * under way and each connection hold it, so no call is ever made on a freed
 * one.
 */
internal class IrohNode private constructor(private val p: Pointer) {
    private var holders = 1
    private var freed = false

    /** One more holder; false when the node is already gone. */
    fun hold(): Boolean = synchronized(this) { if (freed) false else { holders++; true } }

    fun release() {
        val last = synchronized(this) { if (--holders == 0 && !freed) { freed = true; true } else false }
        if (last) try { Iroh.lib.vn_node_close(p); Iroh.lib.vn_node_free(p) } catch (_: Throwable) {}
    }

    /** The address, waiting up to [waitMs] for the relay (0: only what it has now). The caller holds the node. */
    fun address(waitMs: Int): String? {
        val c = Iroh.lib.vn_node_address(p, waitMs) ?: return null
        return try { c.getString(0, "UTF-8") } finally { Iroh.lib.vn_string_free(c) }
    }

    fun accept(kind: Byte, waitMs: Int): Pointer? = Iroh.lib.vn_node_accept(p, kind, waitMs)

    fun dial(address: String, kind: Byte, waitMs: Int, cancel: Pointer?): Pointer? = Iroh.lib.vn_node_dial(p, address, kind, waitMs, cancel)

    val closed: Boolean get() = Iroh.lib.vn_node_is_closed(p) != 0.toByte()

    /** The device's network changed, or the app is in front again: the endpoint checks its sockets and relay at once. */
    fun networkChanged() = Iroh.lib.vn_node_network_changed(p)

    /** Closes every connection and ends the waiting calls (any thread may). */
    fun close() = Iroh.lib.vn_node_close(p)

    companion object {
        /** A new 32-byte identity. */
        fun newKey(): ByteArray = ByteArray(32).also { Iroh.lib.vn_key_generate(it) }

        /** Binds the sockets (it does not wait for a relay); null when it cannot. */
        fun start(key: ByteArray): IrohNode? {
            if (key.size != 32) return null
            return try { Iroh.lib.vn_node_start(key, 0)?.let { IrohNode(it) } } catch (_: Throwable) { null }
        }
    }
}

/**
 * One iroh connection, as [TailcatConnection] is for tailcat. It holds
 * [node] (already held for it by whoever made it) until it is closed.
 */
internal class IrohConnection(
    private val handle: Pointer,
    private val node: IrohNode,
    /** Runs once, after the connection is closed. */
    private val onClose: () -> Unit = {},
) : Transport {
    override val viaTailcat: Boolean get() = true
    override val viaIroh: Boolean get() = true
    /** iroh knows on both sides, at any moment. Never asked of a connection that has been freed. */
    private val freeLock = Any()
    private var freed = false
    override val direct: Boolean? get() = synchronized(freeLock) {
        if (freed || closed.get()) null else Iroh.lib.vn_conn_is_direct(handle) != 0.toByte()
    }
    private val closed = AtomicBoolean(false)
    @Volatile private var readTimeoutMs = 0
    private val readLock = Any()
    private val writeLock = Any()
    private val readBuf = Memory(16_384)
    private val writeBuf = Memory(16_384)
    private var eof = false

    private fun read(b: ByteArray, off: Int, len: Int): Int {
        synchronized(readLock) {
            if (len == 0) return 0
            if (eof) return -1
            if (closed.get()) throw SocketException("closed")
            val n = Iroh.lib.vn_conn_read(handle, readBuf, SizeT(minOf(len, 16_384).toLong()), readTimeoutMs).toLong()
            when {
                n > 0 -> { readBuf.read(0, b, off, n.toInt()); return n.toInt() }
                n == 0L -> { eof = true; return -1 }
                n == -2L -> throw SocketTimeoutException("iroh: read timed out")
                else -> throw SocketException("iroh: connection closed")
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
            if (Iroh.lib.vn_conn_write(handle, writeBuf, SizeT(chunk.toLong())) == 0.toByte()) throw SocketException("iroh: write failed")
            at += chunk
        }
    }

    override val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int = this@IrohConnection.read(b, off, len)
        override fun close() = this@IrohConnection.close()
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = this@IrohConnection.write(b, off, len)
        override fun close() = this@IrohConnection.close()
    }

    override fun setReadTimeout(ms: Int) { readTimeoutMs = ms }

    /** Returns once the other side has every byte (or after 5 s), so closing loses nothing. */
    override fun shutdownOutput() = synchronized(writeLock) {
        if (!closed.get()) Iroh.lib.vn_conn_close_write(handle)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // Ends a read or write that is waiting; then, with nothing inside a call, the connection is freed.
        try { Iroh.lib.vn_conn_close(handle) } catch (_: Throwable) {}
        Thread({
            synchronized(readLock) { synchronized(writeLock) { synchronized(freeLock) {
                freed = true
                try { Iroh.lib.vn_conn_free(handle) } catch (_: Throwable) {}
            } } }
            node.release()
            try { onClose() } catch (_: Throwable) {}
        }, "iroh-close").apply { isDaemon = true }.start()
    }
}
