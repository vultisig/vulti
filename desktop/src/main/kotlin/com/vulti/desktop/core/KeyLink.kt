// The picture on every device (docs/APP-PROTOCOL.md "The picture on every
// device"): after a `done` with `picture_key`, every device that took part
// holds the same picture key, and the connections stay open, star-shaped,
// while the key screens last. Three messages go over them: `picture_made`
// (the first picture made on a device), `picture` (each picture made there,
// whole, in pieces) and `key_checked` (a picture key's check passed there).
// A guest talks only to the host; the host passes each guest's message on to
// every other guest. Nothing is saved (a picture that comes is held in memory
// only); a send that fails is ignored.
package com.vulti.desktop.core

import com.vulti.engine.B64
import com.vulti.engine.JsonObject
import com.vulti.engine.type
import uniffi.vulti_ffi.EmergencyKey
import uniffi.vulti_ffi.HiddenPicture
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/** One device's end of the open connections, from `done` to the end of its key screens. */
interface KeyLink : AutoCloseable {
    /** What the other devices said. Called on the link's own threads. */
    interface Listener {
        /** `picture_made` from device [by]. */
        fun onPictureMade(by: String)
        /** `key_checked` from device [by]. */
        fun onKeyChecked(by: String)
        /** A guest's connection to the host closed. A host is never told: its guests come and go. */
        fun onClosed() {}
        /**
         * The picture [by] made (its [n]th), whole and checked against this
         * device's picture key: [png] as it came (the bytes Save to Files
         * writes), [pixels] decoded from it. Only on a device that dropped
         * its picture key for [by]'s `picture_made`; each [n] higher than the
         * last. In memory only.
         */
        fun onPicture(by: String, n: Int, png: ByteArray, pixels: EmergencyImages.Pixels) {}
        /** Every device has picture [n]: [settled] may have changed. */
        fun onEverywhere(n: Int) {}
    }

    /**
     * This device may leave its key screens (Done, Check key): every device
     * has the picture shown here (`picture_everywhere`), or the connections
     * are closed. Leaving closes the connections a picture is still going over.
     */
    val settled: Boolean

    /** This end is the guest's (one connection, to the host). */
    val guest: Boolean

    /** Starts delivering the other devices' messages to [listener]. */
    fun start(listener: Listener)

    /** `hide` starts here (a `picture_made` meanwhile leaves the picture key be). */
    fun startHiding() {}

    /** `hide` returned with no picture (it can't hold the key, or not an image). */
    fun hideFailed() {}

    /** `hide` returned with the first picture made here: `picture_made` ([by]: this device's name) to the others. A failed send is ignored. */
    fun pictureMade(by: String)

    /**
     * A picture made here ([png], the bytes Save to Files writes), to the
     * others as `picture` pieces ([by]: this device's name): right after
     * [pictureMade] for the first, and for each one made here after it.
     * Returns its `n`, or 0 when nothing is sent.
     */
    fun sendPicture(by: String, png: ByteArray): Int

    /** `key_checked` from this device, to the others. A failed send is ignored. */
    fun keyChecked(by: String)

    /** The host closes every connection, a guest its own. Idempotent. */
    override fun close()

    companion object {
        const val PICTURE_MADE = "picture_made"
        const val PICTURE = "picture"
        const val KEY_CHECKED = "key_checked"
        /** `{"t":"picture_got","by":"<device name>","n":<n>}`: picture `n` is here, whole and checked (guest to host). */
        const val PICTURE_GOT = "picture_got"
        /** `{"t":"picture_everywhere","by":"<host name>","n":<n>}`: every device has picture `n` (host to guests). */
        const val PICTURE_EVERYWHERE = "picture_everywhere"
        /** The most bytes of the PNG in one `picture` message (the engine's). */
        const val PIECE = com.vulti.engine.PictureLink.PIECE
        /** A picture that grows past this is dropped (the engine's). */
        const val MAX_PICTURE = com.vulti.engine.PictureLink.MAX_PICTURE

        /** `{"t":"picture_made","by":"<device name>"}`. */
        fun pictureMade(by: String): JsonObject = mapOf("t" to PICTURE_MADE, "by" to by)

        /** `{"t":"key_checked","by":"<device name>"}`. */
        fun keyChecked(by: String): JsonObject = mapOf("t" to KEY_CHECKED, "by" to by)

        /**
         * [png] as its `picture` messages, in `seq` order:
         * `{"t":"picture","by":"<device name>","n":<n>,"seq":<0,1,...>,"last":<bool>,"data":"<b64 of at most PIECE bytes>"}`.
         */
        fun pieces(by: String, n: Int, png: ByteArray): List<JsonObject> {
            val count = (png.size + PIECE - 1) / PIECE
            return (0 until count).map { seq ->
                val from = seq * PIECE
                mapOf("t" to PICTURE, "by" to by, "n" to n.toLong(), "seq" to seq.toLong(), "last" to (seq == count - 1),
                    "data" to B64.encode(png.copyOfRange(from, minOf(png.size, from + PIECE))))
            }
        }

        /** [m]'s type and `by` if it is one of the picture messages with a device name in `by`; null for anything else (ignored). */
        fun read(m: JsonObject): Pair<String, String>? {
            val t = m.type
            if (t != PICTURE_MADE && t != KEY_CHECKED && t != PICTURE && t != PICTURE_GOT && t != PICTURE_EVERYWHERE) return null
            val by = (m["by"] as? String)?.takeIf { it.isNotBlank() } ?: return null
            return t to by
        }
    }
}

/**
 * The pieces of the pictures one device sends, put back together on the
 * reader's thread (the engine's rule, APP-PROTOCOL.md "The picture on every
 * device"): only a later `n` than the last whole one; one begun replaces any
 * not finished; a `seq` skipped or repeated, a bad piece, or more than
 * [KeyLink.MAX_PICTURE] bytes drops that `n`.
 */
internal class PictureAssembly {
    private var n = 0L
    private var seq = 0L
    private var bad = false
    private var buf: ByteArrayOutputStream? = null
    /** The highest `n` that came whole. */
    var wholeN = 0L
        private set

    /** One piece; the whole PNG and its `n` when [m] was its last. */
    fun piece(m: JsonObject): Pair<Long, ByteArray>? {
        val pn = count(m, "n")?.takeIf { it >= 1 } ?: return null
        val ps = count(m, "seq") ?: return null
        val last = m["last"] as? Boolean ?: return null
        if (pn <= wholeN || pn < n) return null
        if (pn != n) { n = pn; seq = 0; bad = false; buf = ByteArrayOutputStream() }
        if (bad) return null
        val data = (m["data"] as? String)?.let { try { B64.decode(it) } catch (_: Exception) { null } }
        val b = buf
        // A seq skipped or repeated, a bad piece, or too big: this n is dropped.
        if (ps != seq || data == null || b == null || b.size().toLong() + data.size > KeyLink.MAX_PICTURE) {
            bad = true; buf = null; return null
        }
        b.write(data)
        seq++
        if (!last) return null
        buf = null
        wholeN = pn
        return pn to b.toByteArray()
    }

    /** A whole number in [m] at [k], or null. */
    private fun count(m: JsonObject, k: String): Long? =
        (m[k] as? Number)?.takeIf { it !is Double && it !is Float }?.toLong()?.takeIf { it >= 0 }
}

/**
 * The host's end over the [GuestHost] a setup ran on (this computer hosts
 * setup, [SetupHost]): sends go to every guest, in order, off the caller's
 * thread; a guest's message goes on, unchanged, to every other guest, then
 * to the listener. A guest whose connection closes is dropped (an older
 * device closes after `done`). Like the engine's link it holds [key], the
 * setup's picture key, to check a picture from a guest that made it first
 * (it stays the caller's, to destroy after [close]).
 */
class HostKeyLink internal constructor(
    /** The guests now: each one's identity and its send. */
    private val guests: () -> List<Pair<Any, (JsonObject) -> Unit>>,
    /** Starts handing every guest's message (its identity, the message) over, on one thread. */
    private val serve: (onMessage: (Any, JsonObject) -> Unit, onClosed: () -> Unit) -> Unit,
    /** Closes every connection. */
    private val shut: () -> Unit,
    key: HiddenPicture?,
) : KeyLink {
    constructor(host: GuestHost, key: HiddenPicture?) : this(
        guests = { host.guests.map { g -> g to { m: JsonObject -> g.send(m) } } },
        serve = { on, gone -> host.serve(onMessage = { g, m -> on(g, m) }, onClosed = { gone() }) },
        shut = { host.close() },
        key = key,
    )

    override val guest = false
    private val lock = Any()
    @Volatile private var closed = false
    /** Held through an object of the link's own: the caller destroys its own on another thread ([com.vulti.engine.HeldPicture]). */
    private var key: com.vulti.engine.HeldPicture? = key?.let { com.vulti.engine.HeldPicture(it) }
    /** A picture was made here (kept whatever comes); `hide` is running here. */
    private var made = false
    private var hiding = false
    /** The picture key was dropped here for [madeOn]'s picture: pictures from [madeOn] are checked and shown. */
    private var dropped = false
    private var madeOn: String? = null
    /** The `n` of the last picture sent from here; the highest `n` handed to the listener. */
    private var sentN = 0
    private var shownN = 0L
    @Volatile private var listener: KeyLink.Listener? = null
    private val assembly = PictureAssembly()
    /** The highest `n` every device has; each guest's `picture_got`; the guests that made their own; the highest `n` begun from [madeOn]. */
    private var everywhereN = 0
    private val gotBy = HashMap<Any, Long>()
    private val makers = HashSet<Any>()
    private var pendingN = 0L

    override val settled: Boolean get() = synchronized(lock) {
        val mine = if (made) sentN else shownN.toInt()
        closed || (mine > 0 && everywhereN >= mine)
    }
    /** Sends, in order: this computer's own and those passed on. */
    private val out = Executors.newSingleThreadExecutor { r -> Thread(r, "vulti-picture-send").apply { isDaemon = true } }
    /** Checks a whole picture off the reader's thread, so reading and passing on go on meanwhile. */
    private val checker = Executors.newSingleThreadExecutor { r -> Thread(r, "vulti-picture-check").apply { isDaemon = true } }

    override fun start(listener: KeyLink.Listener) {
        this.listener = listener
        // A guest gone: counted without it.
        serve({ from, m -> received(from, m, listener) }, { recount() })
    }

    /** Guest [from]'s message [m], on the serve thread. */
    private fun received(from: Any, m: JsonObject, listener: KeyLink.Listener) {
        if (closed) return
        val (t, by) = KeyLink.read(m) ?: return
        if (t == KeyLink.PICTURE_GOT) {
            // For the host alone: not passed on.
            val n = (m["n"] as? Number)?.toLong() ?: return
            synchronized(lock) { gotBy[from] = maxOf(gotBy[from] ?: 0L, n) }
            recount()
            return
        }
        if (t == KeyLink.PICTURE_EVERYWHERE) return
        // Passed on, as it came, to every other guest.
        for ((g, send) in guests()) if (g !== from) sendTo(send, m)
        when (t) {
            KeyLink.PICTURE -> piece(by, m)
            KeyLink.PICTURE_MADE -> {
                synchronized(lock) {
                    if (madeOn == null) madeOn = by
                    if (!made && !hiding) dropped = true
                    makers.add(from)
                }
                listener.onPictureMade(by)
                recount()
            }
            else -> listener.onKeyChecked(by)
        }
    }

    /** One `picture` piece from [by]: only once this computer dropped its picture key for [by]'s, with none made or being made here. */
    private fun piece(by: String, m: JsonObject) {
        val k = synchronized(lock) {
            if (made || hiding || closed || !dropped || by != madeOn) return
            key ?: return
        }
        (m["n"] as? Number)?.toLong()?.let { n -> synchronized(lock) { if (n > pendingN) pendingN = n } }
        val (n, png) = assembly.piece(m) ?: return
        try { checker.execute { check(by, n, png, k) } } catch (_: Exception) {}
    }

    /** On [checker]: [png] goes to the listener only if it holds the picture key [k]. */
    private fun check(by: String, n: Long, png: ByteArray, k: com.vulti.engine.HeldPicture) {
        val px = try { EmergencyImages.pixels(png) } catch (_: Throwable) { null } ?: return
        val ok = try {
            EmergencyKey.fromPicture(px.rgba, px.width.toUInt(), px.height.toUInt()).use { k.isIn(it) }
        } catch (_: Throwable) { false }
        if (!ok) return
        val l = synchronized(lock) {
            if (closed || made || hiding || n <= shownN) return
            shownN = n
            listener
        } ?: return
        recount()
        l.onPicture(by, n.toInt(), png, px)
    }

    /**
     * Once every device has the picture shown here (made here, or the one
     * followed with no later one coming): this computer and each guest still
     * connected that made none of its own (`picture_got`), `picture_everywhere`
     * to the guests and [KeyLink.Listener.onEverywhere] here.
     */
    fun recount() {
        val (n, l) = synchronized(lock) {
            if (closed) return
            val mine = if (made) sentN else shownN.toInt()
            if (mine == 0 || mine <= everywhereN || (!made && pendingN > mine)) return
            if (guests().any { (g, _) -> g !in makers && (gotBy[g] ?: 0L) < mine }) return
            everywhereN = mine
            mine to listener
        }
        sendAll(mapOf("t" to KeyLink.PICTURE_EVERYWHERE, "by" to "host", "n" to n.toLong()))
        l?.onEverywhere(n)
    }

    private fun sendTo(send: (JsonObject) -> Unit, m: JsonObject) {
        if (closed) return
        // Queued before [close]: still sent, before the connections close.
        try { out.execute { try { send(m) } catch (_: Exception) {} } } catch (_: Exception) {}
    }

    private fun sendAll(m: JsonObject) { for ((_, send) in guests()) sendTo(send, m) }

    override fun startHiding() { synchronized(lock) { hiding = true } }

    override fun hideFailed() { synchronized(lock) { hiding = false; if (madeOn != null && !made) dropped = true } }

    override fun pictureMade(by: String) {
        synchronized(lock) { hiding = false; made = true }
        sendAll(KeyLink.pictureMade(by))
    }

    override fun sendPicture(by: String, png: ByteArray): Int = synchronized(lock) {
        hiding = false
        if (!made || closed || png.isEmpty()) return@synchronized 0
        val n = ++sentN
        // All of one picture's pieces are queued together, so another's never come between them.
        val pieces = KeyLink.pieces(by, n, png)
        for ((_, send) in guests()) for (p in pieces) sendTo(send, p)
        n
    }.also { if (it > 0) recount() }

    override fun keyChecked(by: String) = sendAll(KeyLink.keyChecked(by))

    override fun close() {
        synchronized(lock) { if (closed) return; closed = true; key?.drop(); key = null }
        checker.shutdownNow()
        // After what is already queued; nothing more is queued.
        try { out.execute { shut() } } catch (_: Exception) { shut() }
        out.shutdown()
    }
}

/**
 * An engine run's open connections ([com.vulti.engine.PictureLink]: a
 * guest of setup or of an export, or an export hosted here), as a [KeyLink].
 * The engine keeps its own state of the picture key (whether a
 * `picture_made` drops it, and the pictures that come, which it puts back
 * together and checks against it); the model decides from its own screens
 * what to show. The engine sends as this device's name, once per message.
 */
class EngineKeyLink(private val link: com.vulti.engine.PictureLink) : KeyLink {
    override val guest: Boolean get() = !link.isHost
    /** A guest's host, for "Make it on <host>" (blank in setup). */
    val hostName: String get() = link.hostName
    override val settled: Boolean get() = link.settled

    override fun start(listener: KeyLink.Listener) = link.start(object : com.vulti.engine.PictureLink.Listener {
        override fun onPictureMade(by: String, dropped: Boolean) = listener.onPictureMade(by)
        override fun onKeyChecked(by: String) = listener.onKeyChecked(by)
        override fun onClosed() = listener.onClosed()
        override fun onPicture(by: String, n: Int, png: ByteArray, pixels: com.vulti.engine.PictureLink.Pixels) =
            listener.onPicture(by, n, png, EmergencyImages.Pixels(pixels.rgba, pixels.width, pixels.height))
        override fun onEverywhere(n: Int) = listener.onEverywhere(n)
    }) { png -> EmergencyImages.pixels(png)?.let { com.vulti.engine.PictureLink.Pixels(it.rgba, it.width, it.height) } }

    override fun startHiding() { link.startHiding() }
    override fun hideFailed() = link.hidden(false)
    override fun pictureMade(by: String) = link.hidden(true)
    override fun sendPicture(by: String, png: ByteArray): Int = link.sendPicture(png)
    override fun keyChecked(by: String) = link.keyChecked()
    override fun close() = link.close()
}
