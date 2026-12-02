// Transport for APP-PROTOCOL.md: TCP, 4-byte big-endian length, UTF-8 JSON
// object, at most 1 MiB. Plain Java networking only (no Android classes).
package com.vulti.engine

import uniffi.vulti_ffi.SecureSession
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Base64

const val MAX_FRAME = 1 shl 20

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
    /** The connection goes over tailcat, not the local network. */
    val viaTailcat: Boolean get() = false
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

    /** The connection goes over tailcat, not the local network. */
    val viaTailcat: Boolean get() = transport.viaTailcat

    private val input = DataInputStream(transport.input.buffered())
    private val output = DataOutputStream(transport.output.buffered())
    private val writeLock = Any()

    fun send(frame: JsonObject) {
        val bytes = Json.write(frame).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FRAME) { "frame too large" }
        synchronized(writeLock) {
            output.writeInt(bytes.size)
            output.write(bytes)
            output.flush()
        }
    }

    /** Blocks for the next frame; throws EOFException when the other side closes. */
    fun receive(): JsonObject {
        val length = input.readInt()
        if (length < 0 || length > MAX_FRAME) throw ProtocolException("frame length $length out of range")
        val bytes = ByteArray(length)
        input.readFully(bytes)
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

    /** Seal and send one inner message. Sealing order = sending order. */
    fun send(inner: JsonObject) {
        synchronized(sendLock) {
            val m = extraOnNext?.let { inner + it } ?: inner
            extraOnNext = null
            val sealed = session.seal(Json.write(m).toByteArray(Charsets.UTF_8))
            conn.send(mapOf("t" to "s", "c" to B64.encode(sealed)))
            lastSent = System.currentTimeMillis()
        }
    }

    /** Decrypt one outer frame. Null for frames to ignore; throws RemoteError for `error`. */
    fun unwrap(frame: JsonObject): JsonObject? = when (frame.type) {
        "s" -> {
            val plain = session.open(frame.bytes("c"))
            val inner = try {
                Json.parseObject(String(plain, Charsets.UTF_8))
            } catch (e: JsonException) {
                throw ProtocolException("bad inner JSON")
            }
            if (inner.type == "error") throw RemoteError(inner["reason"] as? String ?: "")
            inner
        }
        "error" -> throw RemoteError(frame["reason"] as? String ?: "")
        else -> null
    }

    fun close() = conn.close()
}
