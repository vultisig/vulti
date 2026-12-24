// Transport for APP-PROTOCOL.md: TCP, 4-byte big-endian length, UTF-8 JSON
// object, at most 1 MiB. Plain Java networking only (no Android classes).
package com.vulti.engine

import uniffi.vulti_ffi.SecureSession
import uniffi.vulti_ffi.VultiException
import uniffi.vulti_ffi.packDelta
import uniffi.vulti_ffi.packSummary
import uniffi.vulti_ffi.unpackSync
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64

const val MAX_FRAME = 1 shl 20

/**
 * A delta part at most (about; as `delta_parts_for` counts it, before packing):
 * small, so that a connection cut part way through a big sync still lands
 * parts, which the next connection's summary then leaves out. The receiver
 * reconciles once a run of parts stops, not after each.
 */
const val DELTA_PART = 64 * 1024

/** Something the other side did wrong, or the user/hub aborted. */
open class ProtocolException(message: String) : Exception(message)

/** The hub (or peer) sent `{"t":"error"}`. */
class RemoteError(val reason: String) : ProtocolException("peer error: $reason")

object B64 {
    fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun decode(text: String): ByteArray = try {
        Base64.getDecoder().decode(text)
    } catch (e: IllegalArgumentException) {
        throw ProtocolException("bad base64")
    }
}

/**
 * Raw sealed frames (APP-PROTOCOL.md "Raw sealed frames"): to a peer that
 * said it reads them (`"raw":1` in its `hello` or `finish`), a sealed frame
 * is its ciphertext with no base64 or JSON around it, and a message's bytes
 * go beside its JSON, not in it.
 */
object RawFrames {
    /** A JSON frame is at most 1 MiB, so the first byte of its length is always 0: this there marks a raw frame. */
    const val MARK = 1
    /** In `hello` and `finish`: this side reads raw sealed frames. */
    const val KEY = "raw"
    /** In a raw frame's inner JSON: the field its attachment is. */
    const val ATTACHED = "_att"

    fun reads(m: JsonObject): Boolean = (m[KEY] as? Number)?.toInt() == 1

    /** In `hello` and `finish`: this side reads packed summaries and deltas (APP-PROTOCOL.md "Packed summaries and deltas"). */
    const val PACK = "pack"
    /**
     * What a person is waiting on goes before everything else a channel has
     * to send (APP-PROTOCOL.md "Two queues"): a one-time code's or a CVV's
     * piece and a member's ask for a code, and the ask to open the camera.
     * Everything else is sync, and waits its turn behind them.
     */
    val PRIORITY = setOf("code_piece", "code_piece_ack", "code_piece_code", "code_ask", "code_give", "code_declined", "code_ask_end",
        "code_ask_done", "code_ask_fwd", "scan_ask", "scan_ask_end")
    /** In an automatic-sync host's `offer`: a priority message waits for this guest, which then does not hold back to let the host connect first. */
    const val NOW = "now"

    fun readsPacked(m: JsonObject): Boolean = (m[PACK] as? Number)?.toInt() == 1

    /** In `hello` and `finish`: this side reads sketches (APP-PROTOCOL.md "Sketches"). */
    const val SKETCH = "sketch"
    /** False only in tests, for a device from before sketches. */
    @Volatile var sketches = true
    val sketchFlag: Int get() = if (sketches) 1 else 0

    fun readsSketches(m: JsonObject): Boolean = (m[SKETCH] as? Number)?.toInt() == 1

    /**
     * [inner] with its `summary` or `delta` packed (half the size: its ids,
     * records and signatures as bytes, not hex), for a raw frame to a peer
     * that reads them. What cannot be packed goes as it is.
     */
    fun packed(inner: JsonObject): JsonObject {
        val s = inner["summary"] as? ByteArray
        val d = inner["delta"] as? ByteArray
        if (s == null && d == null) return inner
        val m = LinkedHashMap(inner)
        if (s != null) m["summary"] = packSummary(s)
        if (d != null) m["delta"] = packDelta(d)
        return m
    }

    /** A received message with a packed `summary` or `delta` unpacked: the rest of the engine only ever sees the JSON form. */
    fun unpacked(inner: JsonObject): JsonObject {
        var m = inner
        for (key in listOf("summary", "delta")) {
            val d = inner[key] as? ByteArray ?: continue
            if (d.isEmpty() || d[0] == '{'.code.toByte()) continue
            m = m + (key to try { unpackSync(d) } catch (e: VultiException) { throw ProtocolException("bad packed $key") })
        }
        return m
    }

    /**
     * What a raw frame seals: the inner JSON's length (4 bytes, big-endian),
     * the inner JSON, then the attachment. The biggest ByteArray field of
     * [inner] goes as the attachment, as it is; any other goes as base64.
     */
    fun plain(inner: JsonObject): ByteArray {
        val attached = inner.entries.filter { it.value is ByteArray }.maxByOrNull { (it.value as ByteArray).size }
        val m = LinkedHashMap<String, Any?>()
        for ((k, v) in inner) if (k != attached?.key) m[k] = if (v is ByteArray) B64.encode(v) else v
        if (attached != null) m[ATTACHED] = attached.key
        val json = Json.write(m).toByteArray(Charsets.UTF_8)
        val bytes = attached?.value as? ByteArray ?: ByteArray(0)
        return java.nio.ByteBuffer.allocate(4 + json.size + bytes.size).putInt(json.size).put(json).put(bytes).array()
    }

    /** The inner message of a raw frame, its attachment under the field it names. */
    fun parse(plain: ByteArray): JsonObject {
        if (plain.size < 4) throw ProtocolException("short raw frame")
        val n = java.nio.ByteBuffer.wrap(plain).int
        if (n < 0 || n > plain.size - 4) throw ProtocolException("bad raw frame")
        val m = try {
            Json.parseObject(String(plain, 4, n, Charsets.UTF_8))
        } catch (e: JsonException) {
            throw ProtocolException("bad inner JSON")
        }
        if (!m.containsKey(ATTACHED)) return m
        val key = m[ATTACHED] as? String
        if (key == null || key == "t" || key == ATTACHED || m.containsKey(key)) throw ProtocolException("bad attachment")
        return (m - ATTACHED) + (key to plain.copyOfRange(4 + n, plain.size))
    }

    /** [inner] for a peer that reads no raw frames: every ByteArray field as base64. */
    fun json(inner: JsonObject): JsonObject = inner.mapValues { (_, v) -> if (v is ByteArray) B64.encode(v) else v }
}

fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

/**
 * A byte stream to another device: a TCP socket on the local network, or a
 * connection inside a tailcat tunnel (Tailcat.kt). Frames and sessions are
 * the same over either.
 */
interface Transport : AutoCloseable {
    val input: java.io.InputStream
    val output: java.io.OutputStream
    /** 0 = wait forever. A read that waits longer throws java.net.SocketTimeoutException. */
    fun setReadTimeout(ms: Int)
    /** Nothing more will be sent; what was sent still arrives. */
    fun shutdownOutput()
    override fun close()
    /** The connection goes over tailcat or iroh, not the local network. */
    val viaTailcat: Boolean get() = false
    /** And of those two, over iroh (Iroh.kt). */
    val viaIroh: Boolean get() = false
    /**
     * Over tailcat or iroh: the bytes now go straight between the two devices
     * (true) or through a relay (false). It changes while the connection
     * lives. Null: not known on this side, which is a tailcat connection this
     * device accepted until its dialer has said ([told]).
     */
    val direct: Boolean? get() = null
    /** This side knows [direct] and the other cannot (tailcat's dialer): it says so in its `ping`s. */
    val tellsRoute: Boolean get() = false
    /** The other side's word on [direct], from its `ping`. */
    fun told(direct: Boolean) {}
}

/** A [Transport] over a TCP socket. */
class SocketTransport(private val socket: Socket) : Transport {
    override val input: java.io.InputStream = socket.getInputStream()
    override val output: java.io.OutputStream = socket.getOutputStream()
    override fun setReadTimeout(ms: Int) { socket.soTimeout = ms }
    override fun shutdownOutput() { socket.shutdownOutput() }
    override fun close() { socket.close() }
}

/** One length-prefixed JSON frame connection. Reads and writes are blocking. */
class FrameConnection(private val transport: Transport) : AutoCloseable {
    constructor(socket: Socket) : this(SocketTransport(socket))

    /** The connection goes over tailcat or iroh, not the local network. */
    val viaTailcat: Boolean get() = transport.viaTailcat
    /** And of those two, over iroh. */
    val viaIroh: Boolean get() = transport.viaIroh
    /** Which transport carries it, as the log and the trial's counts say it: "Wi-Fi" (the local network), "tailcat" or "iroh". */
    val wayName: String get() = if (viaIroh) "iroh" else if (viaTailcat) "tailcat" else "Wi-Fi"
    val direct: Boolean? get() = transport.direct
    val tellsRoute: Boolean get() = transport.tellsRoute
    fun told(direct: Boolean) = transport.told(direct)
    /**
     * How the connection goes, as the status line says it: "local" (the local
     * network), "direct" (tailcat or iroh, device to device) or "relay"
     * (through a relay; also while it is not yet known).
     */
    val routeName: String get() = if (!viaTailcat) shown("local") else if (direct == true) shown("direct") else shown("relay")

    private val input = DataInputStream(transport.input.buffered())
    private val output = DataOutputStream(transport.output.buffered())
    private val writeLock = Any()

    /** The other side said it reads raw sealed frames (its `hello` or `finish`): a [Channel] on this connection sends them. */
    @Volatile var peerReadsRaw = false
    /** And packed summaries and deltas, which go only in raw frames. */
    @Volatile var peerPacks = false
    /** And sketches in place of summaries (APP-PROTOCOL.md "Sketches"). */
    @Volatile var peerSketches = false

    /** Guest: what the host's `finish` says it reads. */
    fun noteFinish(finish: JsonObject) {
        peerReadsRaw = RawFrames.reads(finish)
        peerPacks = RawFrames.readsPacked(finish)
        peerSketches = RawFrames.sketches && RawFrames.readsSketches(finish)
    }

    /** Host: `finish` after the guest's [hello], which says whether it reads raw frames. */
    fun sendFinish(hello: JsonObject, finishMessage: ByteArray) {
        peerReadsRaw = RawFrames.reads(hello)
        peerPacks = RawFrames.readsPacked(hello)
        peerSketches = RawFrames.sketches && RawFrames.readsSketches(hello)
        send(mapOf("t" to "finish", "finish" to B64.encode(finishMessage), RawFrames.KEY to 1, RawFrames.PACK to 1, RawFrames.SKETCH to RawFrames.sketchFlag))
    }

    /** A raw sealed frame: the mark, the length in three bytes, the ciphertext. */
    fun sendRaw(sealed: ByteArray) {
        require(sealed.size <= MAX_FRAME) { "frame too large" }
        synchronized(writeLock) {
            output.writeInt((RawFrames.MARK shl 24) or sealed.size)
            output.write(sealed)
            output.flush()
        }
    }

    fun send(frame: JsonObject) {
        val bytes = Json.write(frame).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FRAME) { "frame too large" }
        synchronized(writeLock) {
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        }
    }

    /**
     * Blocks for the next frame; throws EOFException when the other side closes.
     * A raw sealed frame comes back as `{"t":"s","c":<its ciphertext, a ByteArray>}`.
     */
    fun receive(): JsonObject {
        val header = input.readInt()
        val raw = header ushr 24 == RawFrames.MARK
        val length = if (raw) header and 0xffffff else header
        if (length < 0 || length > MAX_FRAME) throw ProtocolException("frame length $length out of range")
        val bytes = ByteArray(length)
        input.readFully(bytes)
        if (raw) return mapOf("t" to "s", "c" to bytes)
        return try {
            Json.parseObject(String(bytes, Charsets.UTF_8))
        } catch (e: JsonException) {
            throw ProtocolException("bad JSON: ${e.message}")
        }
    }

    /** 0 = wait forever. */
    fun setReadTimeout(ms: Int) { transport.setReadTimeout(ms) }

    /** Nothing more will be sent; what was sent still arrives (a last answer before closing). */
    fun shutdownOutput() { try { transport.shutdownOutput() } catch (_: Exception) {} }

    /**
     * Closes after a last message: over iroh a plain [close] drops what is
     * still on its way, so this waits until the other side has it (5 s at most).
     */
    fun closeSent() { shutdownOutput(); close() }

    override fun close() {
        try { transport.close() } catch (_: Exception) {}
    }

    companion object {
        fun connect(address: InetSocketAddress, timeoutMs: Int = 5000): FrameConnection {
            val socket = Socket()
            socket.tcpNoDelay = true
            socket.connect(address, timeoutMs)
            return FrameConnection(socket)
        }
    }
}

/** A host found by DNS-SD. `name` is the service instance name. */
data class HubCandidate(val name: String, val address: InetSocketAddress)

/**
 * Finds hosts advertising `_vulti._tcp`. Android implements it with NsdManager;
 * tests return loopback addresses. Must block until it has candidates or gives up.
 */
fun interface HubFinder {
    fun find(): List<HubCandidate>

    /**
     * Hands each host to [each] as it is found, so a guest can try it at
     * once; returns when it gives up, or soon after [each] answers false
     * (the guest has its session). By default: [find], then all of them.
     */
    fun findEach(each: (HubCandidate) -> Boolean) { for (c in find()) if (!each(c)) return }
}

/**
 * Advertises this device as a host (`_vulti._tcp` on [port]) while a QR is on
 * screen or a link is open. Android implements it with NsdManager.registerService.
 */
interface Advertiser {
    fun start(name: String, port: Int)
    fun stop()
}

/** An automatic-sync host seen on the network: its instance name and where it listens. */
data class SyncInstance(val name: String, val address: InetSocketAddress)

/**
 * Automatic sync, host (APP-PROTOCOL.md "Automatic sync"): advertise
 * `_vulti._tcp` under [instance] (16 random lowercase hex characters) on
 * [port] with the TXT record `auto=1` and nothing else.
 */
interface SyncAdvertiser {
    fun start(instance: String, port: Int)
    fun stop()
}

/**
 * Automatic sync, guest: browse `_vulti._tcp` and report every instance whose
 * TXT record has `auto=1` ([found], on any thread) and its going away
 * ([lost], by instance name). Android uses NsdManager; tests feed it directly.
 */
interface SyncBrowser {
    fun start(found: (SyncInstance) -> Unit, lost: (String) -> Unit)
    fun stop()
}

internal fun isEof(e: Throwable): Boolean = e is EOFException || e is java.net.SocketException

/**
 * An open session over one connection: in-order sealed send, and a reader
 * thread that puts every received outer frame (or the close) on [events].
 */
class Channel(
    val conn: FrameConnection,
    val session: SecureSession,
    private val events: java.util.concurrent.BlockingQueue<Any>,
) {
    class Frame(val frame: JsonObject)
    class Closed(val error: Throwable)

    private val sendLock = Any()
    @Volatile var lastSent = System.currentTimeMillis()
        private set
    /** When the reader last got a frame off the wire: not when it was handled, so a long reconcile is not silence. */
    @Volatile var lastReceived = System.currentTimeMillis()
        private set

    fun startReader() {
        kotlin.concurrent.thread(name = "vulti-reader", isDaemon = true) {
            try {
                while (true) { val f = conn.receive(); lastReceived = System.currentTimeMillis(); events.put(Frame(f)) }
            } catch (e: Throwable) {
                events.put(Closed(e))
            }
        }
    }

    /** Fields added to the next inner message sent, whatever it is (automatic sync: the host's `tc`). */
    private var extraOnNext: JsonObject? = null

    fun addToNext(fields: JsonObject) { synchronized(sendLock) { extraOnNext = fields } }

    /** Senders waiting with a priority message ([RawFrames.PRIORITY]); and one is sealing and writing now. Under [gate]. */
    private var urgentWaiting = 0
    private var sending = false
    private val gate = Object()

    /**
     * Seal and send one inner message. Sealing order = sending order. One
     * frame is with the network at a time; of the senders that wait for it,
     * those with a priority message go before every one with a sync message
     * (APP-PROTOCOL.md "Two queues").
     */
    fun send(inner: JsonObject) {
        val urgent = inner["t"] in RawFrames.PRIORITY
        synchronized(gate) {
            if (urgent) urgentWaiting++
            try {
                while (sending || (!urgent && urgentWaiting > 0)) gate.wait()
            } finally {
                if (urgent) urgentWaiting--
            }
            sending = true
        }
        try { sendNow(inner, urgent) } finally { synchronized(gate) { sending = false; gate.notifyAll() } }
    }

    private fun sendNow(inner: JsonObject, urgent: Boolean) {
        synchronized(sendLock) {
            // The fields for the next message go with a sync message, which is what reads them.
            var m = if (urgent) inner else (extraOnNext?.let { inner + it } ?: inner).also { extraOnNext = null }
            // A `ping` from the side that knows says how the connection goes.
            if (m["t"] == "ping" && conn.tellsRoute) conn.direct?.let { m = m + ("direct" to it) }
            if (conn.peerReadsRaw) {
                conn.sendRaw(session.seal(RawFrames.plain(if (conn.peerPacks) RawFrames.packed(m) else m)))
            } else {
                val sealed = session.seal(Json.write(RawFrames.json(m)).toByteArray(Charsets.UTF_8))
                conn.send(mapOf("t" to "s", "c" to B64.encode(sealed)))
            }
            lastSent = System.currentTimeMillis()
        }
    }

    /** Decrypt one outer frame. Null for frames to ignore; throws RemoteError for `error`. */
    fun unwrap(frame: JsonObject): JsonObject? = when (frame.type) {
        "s" -> {
            // Raw (the ciphertext came as it is) or the JSON form: both are read, whatever is sent.
            val wasRaw = frame["c"] is ByteArray
            val plain = session.open(frame.bytes("c"))
            val inner = if (wasRaw) RawFrames.unpacked(RawFrames.parse(plain)) else try {
                Json.parseObject(String(plain, Charsets.UTF_8))
            } catch (e: JsonException) {
                throw ProtocolException("bad inner JSON")
            }
            if (inner.type == "error") throw RemoteError(inner["reason"] as? String ?: "")
            if (inner.type == "ping") (inner["direct"] as? Boolean)?.let { conn.told(it) }
            inner
        }
        "error" -> throw RemoteError(frame["reason"] as? String ?: "")
        else -> null
    }

    fun close() = conn.close()
}
