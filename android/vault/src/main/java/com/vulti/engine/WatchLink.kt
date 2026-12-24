// The phone and its watch (docs/APP-PROTOCOL.md "A watch and its phone"):
// the ordinary pinned sessions, over the system's own link between a phone
// and its paired watch in place of a network. That link carries messages,
// not bytes, and says nothing about how near the two are: hence [WatchLink]
// (byte streams over messages) and [NearCheck] (measured by radio). The
// counterpart of apple/Shared/Core/CosignLink.swift. Plain Kotlin, no
// Android imports.
package com.vulti.engine

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What carries a message to the other device's app: a Bluetooth socket in the apps, memory in the tests. */
interface MessageLink {
    /** The largest message it takes, in bytes. */
    val maxMessage: Int
    /** Returns once the other app has the message; throws if it did not get it. Blocks. */
    fun send(message: ByteArray)
}

/**
 * Offers and byte streams between a phone and its watch. Each stream is one
 * connection as TCP would be: the session above it is sealed and pinned, so
 * this layer is trusted with nothing but delivery.
 */
class WatchLink(private val link: MessageLink) {
    private class Out(val message: ByteArray, val failed: (Exception) -> Unit)

    private val lock = Any()
    private val streams = HashMap<String, LinkStream>()
    private val queue = ArrayDeque<Out>()
    private var sending = false

    /** Watch: the phone has a session to offer (the text a QR would show), and the phone's name. */
    @Volatile var onOffer: ((offer: String, from: String) -> Unit)? = null
    /** Phone: the watch app came to the front. */
    @Volatile var onHere: (() -> Unit)? = null
    /** Phone: the watch's user pressed Cancel on "Be a co-signer". */
    @Volatile var onDeclined: (() -> Unit)? = null
    /** Phone: the watch opened a stream, to answer an offer. Called on a thread of its own. */
    @Volatile var onStream: ((FrameConnection) -> Unit)? = null

    fun offer(text: String, from: String) = post(OFFER, NONE, Json.write(mapOf("offer" to text, "from" to from)).toByteArray())
    fun declined() = post(DECLINED, NONE)
    fun here() = post(HERE, NONE)

    /** A new stream to the other device. */
    fun open(): FrameConnection {
        val s = LinkStream(Cosign.random(16), this)
        synchronized(lock) { streams[hex(s.id)] = s }
        post(OPEN, s.id) { s.fail(it) }
        return FrameConnection(s)
    }

    /**
     * Every stream ends: the other device went away, or this app left the
     * screen. The other device is told of each (the stream's own `close`),
     * if it can still be reached: it may hold a session over one that this
     * side never had (the phone has its session once it sent `finish`, the
     * watch only once it has read it), and would keep it, and offer no
     * other, if a stream ended here alone.
     */
    fun closeAll() {
        val all = synchronized(lock) { streams.values.toList().also { streams.clear() } }
        all.forEach { it.fail(null); post(CLOSE, it.id) }
    }

    /** A message from the other device, in the order they were sent. Never blocks. */
    fun received(m: ByteArray) {
        if (m.size < HEAD) return
        val id = m.copyOfRange(1, HEAD)
        val body = m.copyOfRange(HEAD, m.size)
        when (m[0].toInt()) {
            OFFER -> {
                val j = try { Json.parseObject(String(body)) } catch (e: Exception) { return }
                val text = j["offer"] as? String ?: return
                onOffer?.invoke(text, Cosign.name(j["from"]))
            }
            HERE -> onHere?.invoke()
            DECLINED -> onDeclined?.invoke()
            OPEN -> {
                val take = onStream ?: return
                val s = LinkStream(id, this)
                val new = synchronized(lock) {
                    if (hex(id) in streams || streams.size >= MAX_STREAMS) false else { streams[hex(id)] = s; true }
                }
                if (new) thread(name = "vulti-watch-stream", isDaemon = true) { take(FrameConnection(s)) }
            }
            DATA -> synchronized(lock) { streams[hex(id)] }?.take(body)
            CLOSE -> synchronized(lock) { streams.remove(hex(id)) }?.fail(null)
        }
    }

    internal fun forget(s: LinkStream) {
        if (synchronized(lock) { streams.remove(hex(s.id)) != null }) post(CLOSE, s.id)
    }

    /** The bytes one data message carries at most: past the header and the count. */
    internal val chunk: Int get() = link.maxMessage - HEAD - 4

    internal fun data(id: ByteArray, body: ByteArray, failed: (Exception) -> Unit) = post(DATA, id, body, failed)

    /** One message at a time, each once the one before has arrived: the order holds. */
    private fun post(kind: Int, id: ByteArray, body: ByteArray = ByteArray(0), failed: (Exception) -> Unit = {}) {
        val start = synchronized(lock) {
            queue.addLast(Out(byteArrayOf(kind.toByte()) + id + body, failed))
            !sending.also { sending = true }
        }
        if (start) thread(name = "vulti-watch-link", isDaemon = true) {
            while (true) {
                val next = synchronized(lock) { queue.removeFirstOrNull().also { if (it == null) sending = false } } ?: break
                try { link.send(next.message) } catch (e: Exception) { next.failed(e) }
            }
        }
    }

    companion object {
        private const val OFFER = 1
        private const val HERE = 2
        private const val OPEN = 3
        private const val DATA = 4
        private const val CLOSE = 5
        private const val DECLINED = 6
        private const val HEAD = 17
        private const val MAX_STREAMS = 8
        private val NONE = ByteArray(16)
    }
}

/** One connection between a phone and its watch. */
internal class LinkStream(val id: ByteArray, private val link: WatchLink) : Transport {
    private val lock = Object()
    private val parts = ArrayDeque<ByteArray>()
    /** Bytes of the first part already read, and all bytes not read yet. */
    private var offset = 0
    private var unread = 0
    private var ended = false
    private var failure: Exception? = null
    private var timeoutMs = 0
    /** Data messages sent and taken: a gap ends the stream. */
    private var sent = 0
    private var taken = 0

    override val input: InputStream = object : InputStream() {
        override fun read(): Int { val b = ByteArray(1); return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff }

        override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(lock) {
            if (len == 0) return 0
            val end = System.nanoTime() + timeoutMs * 1_000_000L
            while (parts.isEmpty()) {
                failure?.let { throw IOException("the watch link: ${it.message}") }
                if (ended) return -1
                if (timeoutMs == 0) lock.wait() else {
                    val left = end - System.nanoTime()
                    if (left <= 0) throw SocketTimeoutException("no answer")
                    TimeUnit.NANOSECONDS.timedWait(lock, left)
                }
            }
            val p = parts.first()
            val n = minOf(len, p.size - offset)
            System.arraycopy(p, offset, b, off, n)
            offset += n; unread -= n
            if (offset == p.size) { parts.removeFirst(); offset = 0 }
            n
        }
    }

    override val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            var at = off
            while (at < off + len) {
                val n = minOf(link.chunk, off + len - at)
                synchronized(lock) {
                    if (ended) throw IOException("closed")
                    val c = sent++
                    val count = byteArrayOf((c ushr 24).toByte(), (c ushr 16).toByte(), (c ushr 8).toByte(), c.toByte())
                    // Under the lock, so two writers' messages go out in the order they are numbered.
                    link.data(id, count + b.copyOfRange(at, at + n)) { fail(it) }
                }
                at += n
            }
        }
    }

    override fun setReadTimeout(ms: Int) { synchronized(lock) { timeoutMs = ms } }

    /** What was sent still arrives: the end goes after it. */
    override fun shutdownOutput() = close()

    override fun close() { fail(null); link.forget(this) }

    fun take(body: ByteArray) {
        if (body.size < 4) return
        val n = (0..3).fold(0) { a, i -> (a shl 8) or (body[i].toInt() and 0xff) }
        val ok = synchronized(lock) {
            if (ended) return
            if (n != taken || unread > MAX_UNREAD) false else {
                taken++
                if (body.size > 4) { parts.addLast(body.copyOfRange(4, body.size)); unread += body.size - 4 }
                lock.notifyAll()
                true
            }
        }
        if (!ok) { fail(IOException("message $n out of order")); link.forget(this) }
    }

    /** The end: null when a side closed it. What came before is still read. */
    fun fail(e: Exception?) = synchronized(lock) {
        if (!ended) { ended = true; failure = e }
        lock.notifyAll()
    }

    private companion object {
        /** Nothing a session sends comes near this unread. */
        const val MAX_UNREAD = 8 shl 20
    }
}
