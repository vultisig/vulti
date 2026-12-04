package com.vulti.engine

import uniffi.vulti_ffi.HiddenPicture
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
 * - `{"t":"key_checked","by":"<device name>"}`: [keyChecked], when a check
 *   of the picture key passes here.
 *
 * Incoming ones (this device's own never come back) and, on a guest, the
 * connection closing go to the [Listener] given to [start], on the link's
 * own thread. A send that fails is ignored; nothing is sent after a
 * connection closes. [close] when this device's key screens end: a host
 * closes every connection, a guest its own; [picture] is dropped then, and
 * on a guest when its connection closes. The picture key is never saved.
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
        if (setup) "Make it on your other device"
        else "Make it on ${hostName.ifBlank { "the other device" }}, or export the emergency key again"

    /** Sends, in order, off the caller's thread (the main thread on Android); then [close]. */
    private val out = Executors.newSingleThreadExecutor { r -> Thread(r, "vulti-picture-send").apply { isDaemon = true } }
    @Volatile private var started = false
    private var checkedSent = false

    /** Still open: the guest's connection, or any of the host's. */
    val isOpen: Boolean get() = !closed && peers.any { it.open }

    /** Starts reading; [listener] hears what comes (messages already queued too). */
    fun start(listener: Listener) {
        synchronized(lock) { if (started || closed) return; started = true }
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
                    // A guest's one connection: the picture key goes with it. A host keeps its own.
                    if (!isHost) {
                        val tell = synchronized(lock) { (!closed).also { closed = true; picture = null } }
                        if (tell) listener.onClosed()
                    }
                    continue
                }
                if (closed) continue
                val by = m["by"] as? String ?: continue
                when (m.type) {
                    "picture_made", "key_checked" -> {
                        // The host passes it on, as it came, to every other guest.
                        if (isHost) for (p in peers) if (p !== from) sendTo(p, m)
                        if (m.type == "picture_made") {
                            val dropped = synchronized(lock) {
                                if (madeOn == null) madeOn = by
                                (!made && !hiding && picture != null).also { if (it) picture = null }
                            }
                            listener.onPictureMade(by, dropped)
                        } else listener.onKeyChecked(by)
                    }
                    else -> {} // unknown: ignore
                }
            }
        }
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
        synchronized(lock) { picture = null; if (closed && out.isShutdown) return; closed = true }
        val shut = {
            for (p in peers) { p.open = false; try { p.close() } catch (_: Exception) {} }
            inbox.put(Stop)
        }
        try { out.execute(shut) } catch (_: Exception) { shut() }
        out.shutdown()
    }
}
