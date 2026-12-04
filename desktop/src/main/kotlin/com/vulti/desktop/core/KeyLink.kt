// The picture on every device (docs/APP-PROTOCOL.md "The picture on every
// device"): after a `done` with `picture_key`, every device that took part
// holds the same picture key, and the connections stay open, star-shaped,
// while the key screens last. Two messages go over them: `picture_made`
// (the first picture made on a device) and `key_checked` (a picture key's
// check passed there). A guest talks only to the host; the host passes each
// guest's message on to every other guest. Nothing is saved; a send that
// fails is ignored.
package com.vulti.desktop.core

import com.vulti.engine.JsonObject
import com.vulti.engine.type

/** One device's end of the open connections, from `done` to the end of its key screens. */
interface KeyLink : AutoCloseable {
    /** What the other devices said. Called on the link's own thread. */
    interface Listener {
        /** `picture_made` from device [by]. */
        fun onPictureMade(by: String)
        /** `key_checked` from device [by]. */
        fun onKeyChecked(by: String)
        /** A guest's connection to the host closed. A host is never told: its guests come and go. */
        fun onClosed() {}
    }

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

    /** `key_checked` from this device, to the others. A failed send is ignored. */
    fun keyChecked(by: String)

    /** The host closes every connection, a guest its own. Idempotent. */
    override fun close()

    companion object {
        const val PICTURE_MADE = "picture_made"
        const val KEY_CHECKED = "key_checked"

        /** `{"t":"picture_made","by":"<device name>"}`. */
        fun pictureMade(by: String): JsonObject = mapOf("t" to PICTURE_MADE, "by" to by)

        /** `{"t":"key_checked","by":"<device name>"}`. */
        fun keyChecked(by: String): JsonObject = mapOf("t" to KEY_CHECKED, "by" to by)

        /** [m] if it is one of the two messages with a device name in `by`; null for anything else (ignored). */
        fun read(m: JsonObject): Pair<String, String>? {
            val t = m.type
            if (t != PICTURE_MADE && t != KEY_CHECKED) return null
            val by = (m["by"] as? String)?.takeIf { it.isNotBlank() } ?: return null
            return t to by
        }

        /** [m] to [listener], if it is one of the two messages. */
        fun deliver(m: JsonObject, listener: Listener): Boolean {
            val (t, by) = read(m) ?: return false
            if (t == PICTURE_MADE) listener.onPictureMade(by) else listener.onKeyChecked(by)
            return true
        }
    }
}

/**
 * The host's end over the [GuestHost] a setup ran on (this computer hosts
 * setup, [SetupHost]): sends go to every guest; a guest's message goes on,
 * unchanged, to every other guest, then to the listener. A guest whose
 * connection closes is dropped (an older device closes after `done`).
 */
class HostKeyLink(private val host: GuestHost) : KeyLink {
    override val guest = false
    @Volatile private var closed = false

    override fun start(listener: KeyLink.Listener) {
        host.serve(
            onMessage = { from, m ->
                if (!closed && KeyLink.read(m) != null) {
                    for (g in host.guests) if (g !== from) try { g.send(m) } catch (_: Exception) {}
                    KeyLink.deliver(m, listener)
                }
            },
            onClosed = {},
        )
    }

    private fun sendAll(m: JsonObject) {
        if (closed) return
        for (g in host.guests) try { g.send(m) } catch (_: Exception) {}
    }

    override fun pictureMade(by: String) = sendAll(KeyLink.pictureMade(by))
    override fun keyChecked(by: String) = sendAll(KeyLink.keyChecked(by))

    override fun close() {
        if (closed) return
        closed = true
        host.close()
    }
}

/**
 * An engine run's open connections ([com.vulti.engine.PictureLink]: a
 * guest of setup or of an export, or an export hosted here), as a [KeyLink]:
 * the transport only. The model keeps its own picture key and decides from
 * its own screens whether a `picture_made` drops it (the same rule the
 * engine's link applies to its copy). The engine sends as this device's
 * name, once per message.
 */
class EngineKeyLink(private val link: com.vulti.engine.PictureLink) : KeyLink {
    override val guest: Boolean get() = !link.isHost
    /** A guest's host, for "Make it on <host>" (blank in setup). */
    val hostName: String get() = link.hostName

    override fun start(listener: KeyLink.Listener) = link.start(object : com.vulti.engine.PictureLink.Listener {
        override fun onPictureMade(by: String, dropped: Boolean) = listener.onPictureMade(by)
        override fun onKeyChecked(by: String) = listener.onKeyChecked(by)
        override fun onClosed() = listener.onClosed()
    })

    override fun startHiding() { link.startHiding() }
    override fun hideFailed() = link.hidden(false)
    override fun pictureMade(by: String) = link.hidden(true)
    override fun keyChecked(by: String) = link.keyChecked()
    override fun close() = link.close()
}
