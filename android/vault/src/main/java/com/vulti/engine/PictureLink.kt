package com.vulti.engine

import uniffi.vulti_ffi.EmergencyKey
import uniffi.vulti_ffi.HiddenPicture
import java.io.ByteArrayOutputStream
import java.util.concurrent.BlockingQueue
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * The picture on every device (APP-PROTOCOL.md "The picture on every
 * device"): after a `done` with `picture_key`, the run's connections stay
 * open through the key screens, and this device holds the picture key here
 * ([picture]) only while they do. Star-shaped: a guest talks only to the
 * host, and the host passes each guest's message on, unchanged, to every
 * other guest.
 *
 * - `{"t":"picture_made","by":"<device name>"}`: sent once, when `hide`
 *   first returns on this device ([hidden]). One that comes while this
 *   device has made no picture and is hiding none drops [picture].
 * - `{"t":"picture","by":"<device name>","n":<1,2,...>,"seq":<0,1,...>,"last":<bool>,"data":"<b64 piece>"}`:
 *   [sendPicture], the finished picture's PNG right after `picture_made`,
 *   and again (`n` + 1) for each other picture made here; cut into pieces
 *   of at most [PIECE] bytes, the pieces of one `n` never mixed with
 *   another's. A device told `picture_made` that made no picture and is
 *   hiding none puts the pieces of the device named there back together
 *   (a `seq` skipped or repeated, or more than [MAX_PICTURE] bytes, drops
 *   that `n`), decodes the whole PNG with the `decode` given to [start],
 *   and hands it to [Listener.onPicture] only if `EmergencyKey.fromPicture`
 *   reads it and the key `isKeyOf` this device's picture key; a later `n`
 *   replaces it. The received PNG is never kept here.
 * - `{"t":"key_checked","by":"<device name>"}`: [keyChecked], when a check
 *   of the picture key passes here.
 * - `{"t":"picture_got","by":"<device name>","n":<n>}`: sent once a picture
 *   that came is whole and checked here (just before [Listener.onPicture]).
 *   A guest sends it to the host, which does not pass it on.
 * - `{"t":"picture_everywhere","by":"<host name>","n":<n>}`: the host's, to
 *   every guest, once every device has picture `n` ([recount]). Until then
 *   no device leaves the key screens ([settled]): leaving closes the
 *   connections the picture is still going over.
 *
 * Incoming ones (this device's own never come back) and, on a guest, the
 * connection closing go to the [Listener] given to [start], on the link's
 * own threads (a received picture is checked on a thread of its own, so
 * reading and passing on go on meanwhile). A send that fails is ignored;
 * nothing is sent after a connection closes. [close] when this device's key
 * screens end: a host closes every connection, a guest its own; [picture]
 * is dropped then, and on a guest when its connection closes. The picture
 * key is never saved.
 *
 * A device that dropped [picture] for another's `picture_made` still holds
 * the key, privately, to check the pictures that come (every later `n`),
 * until its key screens end or its connection closes: the picture it shows
 * is the key in any case.
 */
class PictureLink internal constructor(
    /** This device's name, sent as `by`. */
    private val myName: String,
    picture: HiddenPicture,
    /** The run's queue its readers still feed. */
    private val inbox: BlockingQueue<Any>,
    /** One of [inbox]'s items as a message from a peer, its end (`m` null), or null to skip. */
    private val read: (Any) -> Incoming?,
    private val peers: List<Peer>,
    /** The export's or setup's host; false on a guest. */
    val isHost: Boolean,
    /** A setup (two devices), not an export: the closed line names "your other device". */
    val setup: Boolean,
    /** A guest: the host's name, for "Make it on <host>". */
    val hostName: String,
) {
    interface Listener {
        /** Another device made a picture first ([by] its name); [dropped]: this one dropped its picture key for it. */
        fun onPictureMade(by: String, dropped: Boolean) {}
        /** A check of the picture key passed on another device. */
        fun onKeyChecked(by: String) {}
        /** A guest: its connection to the host closed (never on a host); the picture key is gone. */
        fun onClosed() {}
        /**
         * The picture [by] made (its [n]th), whole and checked: [png] as it
         * came (the bytes its Save to Files writes), [pixels] decoded from it.
         * Only on a device that dropped its picture key for [by]'s
         * `picture_made`; each [n] higher than the last. In memory only.
         */
        fun onPicture(by: String, n: Int, png: ByteArray, pixels: Pixels) {}
        /** Every device has picture [n] (`picture_everywhere`, or on the host its own count): see [settled]. */
        fun onEverywhere(n: Int) {}
    }

    /** A picture's pixels: opaque RGBA, [width] x [height], as `EmergencyKey.fromPicture` reads them. */
    class Pixels(val rgba: ByteArray, val width: Int, val height: Int)

    companion object {
        /** The most bytes of the PNG in one `picture` message (base64 then sealing keep the frame under [MAX_FRAME]). */
        const val PIECE = 262144
        /** A picture that grows past this is dropped. */
        const val MAX_PICTURE = 16 shl 20
    }

    internal class Peer(val key: Any, val send: (JsonObject) -> Unit, val close: () -> Unit) {
        @Volatile var open = true
    }

    internal class Incoming(val from: Any, val m: JsonObject?)

    private object Stop

    private val lock = Any()
    /** The picture key, while it lives here; null once dropped. In memory only. */
    @Volatile var picture: HiddenPicture? = picture
        private set
    /** A picture was made here (`hide` returned): it is kept whatever comes. */
    @Volatile var made = false
        private set
    /** `hide` is running here: a `picture_made` that comes meanwhile leaves the picture key. */
    @Volatile var hiding = false
        private set
    /** The device that made the picture first, once told. */
    @Volatile var madeOn: String? = null
        private set
    /** A guest's connection closed (or this device closed its own). */
    @Volatile var closed = false
        private set
    /** The picture key was dropped here: no new picture from it. */
    val dropped: Boolean get() = picture == null

    /** The second line of "No picture was made here". */
    val noPictureLine: String get() =
        if (setup) tr("Make it on your other device")
        else if (hostName.isBlank()) tr("Make it on the other device, or export the emergency key again")
        else tr("Make it on {0}, or export the emergency key again", shownDevice(hostName))

    /** Sends, in order, off the caller's thread (the main thread on Android); then [close]. */
    private val out = Executors.newSingleThreadExecutor { r -> Thread(r, "vulti-picture-send").apply { isDaemon = true } }
    @Volatile private var started = false
    private var checkedSent = false

    /** The picture key, kept to check pictures that come after [picture] was dropped; null once the key screens end or the connection closes. */
    private var key: HeldPicture? = picture?.let { HeldPicture(it) }
    /** [close] was called: nothing more goes to the listener. */
    @Volatile private var ended = false
    @Volatile private var listener: Listener? = null
    private var decode: (ByteArray) -> Pixels? = { null }
    /** The `n` of the last picture sent from here. */
    private var sentN = 0L
    /** On the reader thread: the picture being put back together, its next `seq`; [asmBad]: this `n` was dropped. */
    private var asmN = 0L
    private var asmSeq = 0L
    private var asmBad = false
    private var asm: ByteArrayOutputStream? = null
    /** The highest `n` that came whole. */
    private var wholeN = 0L
    /** The highest `n` handed to the listener. */
    private var shownN = 0L
    /** The highest `n` every device has (`picture_everywhere`, or the host's own count). */
    private var everywhereN = 0L
    /** The host: the highest `n` each guest said it has (`picture_got`). */
    private val gotBy = HashMap<Peer, Long>()
    /** The host: the guests that made a picture of their own (`picture_made`); theirs is theirs. */
    private val makers = HashSet<Peer>()
    /** The host: the highest `n` begun here from the device it follows, shown or not. */
    private var pendingN = 0L

    /**
     * This device may leave its key screens (Done, Check key): every device
     * has the picture shown here (`picture_everywhere` with its `n`), or the
     * connections are closed, so nothing more can come or go.
     */
    val settled: Boolean get() = synchronized(lock) {
        val mine = if (made) sentN else shownN
        closed || !peers.any { it.open } || (mine > 0 && everywhereN >= mine)
    }

    /** Checks a whole picture off the reader thread. */
    private val checker = Executors.newSingleThreadExecutor { r -> Thread(r, "vulti-picture-check").apply { isDaemon = true } }

    /** Still open: the guest's connection, or any of the host's. */
    val isOpen: Boolean get() = !closed && peers.any { it.open }

    /**
     * Starts reading; [listener] hears what comes (messages already queued
     * too). [decode]: a picture file's pixels (as for reading a picture the
     * user chose), or null if it is not an image; without it no picture that
     * comes is shown.
     */
    fun start(listener: Listener, decode: ((ByteArray) -> Pixels?)? = null) {
        synchronized(lock) {
            if (started || closed) return
            started = true
            this.listener = listener
            if (decode != null) this.decode = decode
        }
        thread(name = "vulti-picture", isDaemon = true) {
            while (true) {
                val e = inbox.take()
                if (e === Stop) return@thread
                val inc = try { read(e) } catch (_: Throwable) { null } ?: continue
                val from = peers.firstOrNull { it.key === inc.from } ?: continue
                val m = inc.m
                if (m == null) {
                    if (!from.open) continue
                    from.open = false
                    // A host counts without it; a guest's one connection: the picture key goes with it.
                    if (isHost) recount()
                    else {
                        val tell = synchronized(lock) { (!closed).also { closed = true; picture = null; key?.drop(); key = null } }
                        asm = null
                        if (tell) listener.onClosed()
                    }
                    continue
                }
                if (closed) continue
                val by = m["by"] as? String ?: continue
                when (m.type) {
                    "picture" -> {
                        // The host passes each piece on as it comes, to every other guest.
                        if (isHost) for (p in peers) if (p !== from) sendTo(p, m)
                        piece(by, m)
                    }
                    "picture_got" -> if (isHost) {
                        val n = count(m, "n") ?: continue
                        synchronized(lock) { gotBy[from] = maxOf(gotBy[from] ?: 0L, n) }
                        recount()
                    }
                    "picture_everywhere" -> if (!isHost) {
                        val n = count(m, "n")?.takeIf { it >= 1 } ?: continue
                        val l = synchronized(lock) { if (n <= everywhereN) null else { everywhereN = n; listener } }
                        l?.onEverywhere(n.toInt())
                    }
                    "picture_made", "key_checked" -> {
                        // The host passes it on, as it came, to every other guest.
                        if (isHost) for (p in peers) if (p !== from) sendTo(p, m)
                        if (m.type == "picture_made") {
                            val dropped = synchronized(lock) {
                                if (madeOn == null) madeOn = by
                                (!made && !hiding && picture != null).also { if (it) picture = null }
                            }
                            if (isHost) synchronized(lock) { makers.add(from) }
                            listener.onPictureMade(by, dropped)
                            recount()
                        } else listener.onKeyChecked(by)
                    }
                    else -> {} // unknown: ignore
                }
            }
        }
    }

    /**
     * The picture made here, [png] exactly as Save to Files writes it, to
     * every other device: call right after [hidden] for each picture made
     * here (the first one's `picture_made` goes first). Returns its `n`, or
     * 0 when nothing is sent (no picture made here, or the connection closed).
     */
    fun sendPicture(png: ByteArray): Int = synchronized(lock) {
        if (!made || closed || png.isEmpty()) return@synchronized 0
        val n = ++sentN
        // All of one picture's pieces are queued together, so another's never come between them.
        val count = (png.size + PIECE - 1) / PIECE
        for (seq in 0 until count) {
            val from = seq * PIECE
            broadcast(mapOf(
                "t" to "picture", "by" to myName, "n" to n, "seq" to seq.toLong(), "last" to (seq == count - 1),
                "data" to B64.encode(png.copyOfRange(from, minOf(png.size, from + PIECE))),
            ))
        }
        n.toInt()
    }.also { if (it > 0) recount() }

    /** A whole number in [m] at [k], or null. */
    private fun count(m: JsonObject, k: String): Long? =
        (m[k] as? Number)?.takeIf { it !is Double && it !is Float }?.toLong()?.takeIf { it >= 0 }

    /** On the reader thread: one `picture` piece from [by]. */
    private fun piece(by: String, m: JsonObject) {
        val k = synchronized(lock) {
            // Only a device that dropped its key for [by]'s picture_made, and is making none of its own.
            if (made || hiding || closed || picture != null || by != madeOn) return
            key ?: return
        }
        val n = count(m, "n")?.takeIf { it >= 1 } ?: return
        if (isHost) synchronized(lock) { if (n > pendingN) pendingN = n }
        val seq = count(m, "seq") ?: return
        val last = m["last"] as? Boolean ?: return
        // Only a later picture than the last whole one; one begun replaces any not finished.
        if (n <= wholeN || n < asmN) return
        if (n != asmN) { asmN = n; asmSeq = 0; asmBad = false; asm = ByteArrayOutputStream() }
        if (asmBad) return
        val data = (m["data"] as? String)?.let { try { B64.decode(it) } catch (_: Exception) { null } }
        val buf = asm
        // A seq skipped or repeated, a bad piece, or too big: this n is dropped.
        if (seq != asmSeq || data == null || buf == null || buf.size().toLong() + data.size > MAX_PICTURE) {
            asmBad = true; asm = null; return
        }
        buf.write(data)
        asmSeq++
        if (!last) return
        asm = null
        wholeN = n
        val png = buf.toByteArray()
        try { checker.execute { check(by, n, png, k) } } catch (_: Exception) {}
    }

    /** On [checker]: [png] goes to the listener only if it holds this device's picture key [k]. */
    private fun check(by: String, n: Long, png: ByteArray, k: HeldPicture) {
        val px = try { decode(png) } catch (_: Throwable) { null } ?: return
        val ok = try {
            val read: EmergencyKey = EmergencyKey.fromPicture(px.rgba, px.width.toUInt(), px.height.toUInt())
            try { k.isIn(read) } finally { read.destroy() }
        } catch (_: Throwable) { false }
        if (!ok) return
        val l = synchronized(lock) {
            if (ended || made || hiding || n <= shownN) return
            shownN = n
            listener
        } ?: return
        // It is here: the host counts it; a guest tells the host.
        if (isHost) recount() else broadcast(mapOf("t" to "picture_got", "by" to myName, "n" to n))
        l.onPicture(by, n.toInt(), png, px)
    }

    /**
     * The host: once every device has the picture shown here (its own, or
     * the one it follows, with no later one coming), `picture_everywhere` to
     * every guest and [Listener.onEverywhere] here. Every device: this one,
     * each guest still open that made none of its own (`picture_got` with
     * that `n` or later). Called whenever any of that changes.
     */
    private fun recount() {
        if (!isHost) return
        val (n, l) = synchronized(lock) {
            if (ended) return
            val mine = if (made) sentN else shownN
            if (mine == 0L || mine <= everywhereN || (!made && pendingN > mine)) return
            if (peers.any { it.open && it !in makers && (gotBy[it] ?: 0L) < mine }) return
            everywhereN = mine
            mine to listener
        }
        broadcast(mapOf("t" to "picture_everywhere", "by" to myName, "n" to n))
        l?.onEverywhere(n.toInt())
    }

    /** `hide` starts here: the picture key to hide, or null when it was dropped. */
    fun startHiding(): HiddenPicture? = synchronized(lock) { picture?.also { hiding = true } }

    /**
     * `hide` returned here: [ok] a picture was made (the first one tells the
     * others, once), else none. A device told meanwhile that the picture was
     * made elsewhere, with none made here, drops the picture key now.
     */
    fun hidden(ok: Boolean) {
        val tell = synchronized(lock) {
            hiding = false
            if (ok) (!made).also { made = true }
            else { if (madeOn != null && !made) picture = null; false }
        }
        if (tell) broadcast(mapOf("t" to "picture_made", "by" to myName))
    }

    /** The check of the picture key passed here: tells the others, once. */
    fun keyChecked() {
        synchronized(lock) { if (checkedSent) return; checkedSent = true }
        broadcast(mapOf("t" to "key_checked", "by" to myName))
    }

    private fun broadcast(m: JsonObject) { for (p in peers) sendTo(p, m) }

    private fun sendTo(p: Peer, m: JsonObject) {
        if (closed) return
        try {
            out.execute {
                // Nothing is sent after a connection closes; a send that fails is ignored.
                if (p.open) try { p.send(m) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    /** This device's key screens ended: drops the picture key and closes the connection(s), after what is already being sent. */
    fun close() {
        synchronized(lock) { picture = null; key?.drop(); key = null; ended = true; if (closed && out.isShutdown) return; closed = true }
        checker.shutdownNow()
        val shut = {
            for (p in peers) { p.open = false; try { p.close() } catch (_: Exception) {} }
            inbox.put(Stop)
        }
        try { out.execute(shut) } catch (_: Exception) { shut() }
        out.shutdown()
    }
}

/**
 * A link's own hold on the picture key, for its checks. The key's owner
 * destroys its object when its key screens end, on another thread than the
 * check's; a destroyed object passed as an argument is read after it was
 * freed. So the link holds the same key through an object of its own, and
 * a check and [drop] never overlap.
 */
internal class HeldPicture(from: HiddenPicture) {
    private val own: HiddenPicture? = try { HiddenPicture(uniffi.vulti_ffi.UniffiWithHandle, from.uniffiCloneHandle()) } catch (_: Throwable) { null }
    private var gone = own == null

    /** [read] holds this picture key; false once dropped. */
    @Synchronized fun isIn(read: EmergencyKey): Boolean = !gone && read.isKeyOf(own!!)

    @Synchronized fun drop() {
        if (gone) return
        gone = true
        try { own?.destroy() } catch (_: Exception) {}
    }
}
