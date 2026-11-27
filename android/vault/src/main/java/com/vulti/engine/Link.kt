// The link that stays open after an unlock (APP-PROTOCOL.md "The link stays
// open"): live sync with `summary` / `delta` / `changed`, `ping` every 20 s of
// silence, lost after 50 s with nothing received, `bye` on lock. Both roles
// run the same code. Plain Kotlin.
//
// One thread (vulti-link) owns all protocol logic; the reader thread and the
// rest of the app only put events on its queue, so there are no races between
// sends.
package com.vulti.engine

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

interface LinkListener {
    /** Linked or not, the peer's name, and when the last delta was applied (ms, 0 = never). */
    fun onLinkState(linked: Boolean, peerName: String, syncedAtMs: Long) {}
}

class Link internal constructor(
    private val channel: Channel,
    /** The queue the channel's reader thread already feeds. */
    private val events: LinkedBlockingQueue<Any>,
    val peerName: String,
    private val vault: VaultSession,
    private val pingMs: Long = 20_000,
    private val deadMs: Long = 50_000,
    /** Runs once when the link ends (host: stop listening and advertising). */
    private val onEnd: () -> Unit = {},
) {
    private object LocalChanged
    private object Bye
    private object Tick

    val listeners = java.util.concurrent.CopyOnWriteArrayList<LinkListener>()

    @Volatile var linked = true
        private set
    @Volatile var syncedAtMs = 0L
        private set
    /** Why the link ended, for logs and tests. */
    @Volatile var endReason: String? = null
        private set

    private val vaultListener = object : VaultSession.Listener {
        override fun onLogChanged() { if (linked) events.put(LocalChanged) }
    }

    private var lastReceived = System.currentTimeMillis()

    fun start() {
        vault.listeners.add(vaultListener)
        thread(name = "vulti-link", isDaemon = true) { loop() }
        thread(name = "vulti-link-tick", isDaemon = true) {
            while (linked) {
                try { Thread.sleep(minOf(1000L, pingMs / 4).coerceAtLeast(10)) } catch (_: InterruptedException) { break }
                events.put(Tick)
            }
        }
    }

    /** Lock / app closed: send `bye` and close. The other side stays unlocked. */
    fun bye() { if (linked) events.put(Bye) }

    private fun notifyState() = listeners.forEach { it.onLinkState(linked, peerName, syncedAtMs) }

    private fun send(m: JsonObject) = channel.send(m)

    private fun loop() {
        try {
            // Step 6: initial sync, both directions at once.
            send(mapOf("t" to "summary", "summary" to B64.encode(vault.summary())))
            lastReceived = System.currentTimeMillis()
            while (linked) {
                val ev = events.poll(1, TimeUnit.SECONDS)
                when (ev) {
                    is Channel.Frame -> {
                        lastReceived = System.currentTimeMillis()
                        channel.unwrap(ev.frame)?.let { handle(it) }
                    }
                    is Channel.Closed -> { end(if (isEof(ev.error)) "closed" else "error: ${ev.error.message}"); return }
                    LocalChanged -> send(mapOf("t" to "changed"))
                    Bye -> {
                        try { send(mapOf("t" to "bye")) } catch (_: Exception) {}
                        end("bye sent"); return
                    }
                    else -> {} // Tick or timeout: fall through to the timers
                }
                if (!linked) return
                val now = System.currentTimeMillis()
                if (now - lastReceived >= deadMs) { end("timeout"); return }
                if (now - channel.lastSent >= pingMs) send(mapOf("t" to "ping"))
            }
        } catch (e: RemoteError) {
            end("peer error: ${e.reason}")
        } catch (e: Throwable) {
            if (e !is LockedException) {
                try { send(mapOf("t" to "error", "reason" to (e.message ?: "error"))) } catch (_: Exception) {}
            }
            end("error: ${e.message ?: e::class.java.simpleName}")
        }
    }

    private fun handle(m: JsonObject) {
        when (m.type) {
            "summary" -> send(mapOf("t" to "delta", "delta" to B64.encode(vault.deltaFor(m.bytes("summary")))))
            "delta" -> {
                val reconcileChanged = vault.applyDelta(m.bytes("delta"))
                syncedAtMs = System.currentTimeMillis()
                notifyState()
                if (reconcileChanged) send(mapOf("t" to "changed"))
            }
            "changed" -> send(mapOf("t" to "summary", "summary" to B64.encode(vault.summary())))
            "bye" -> end("bye received")
            else -> {} // ping and unknown t: nothing to do
        }
    }

    @Synchronized
    private fun end(reason: String) {
        if (!linked) return
        linked = false
        endReason = reason
        vault.listeners.remove(vaultListener)
        channel.close()
        try { vault.ensureReady() } catch (_: Exception) {}
        try { onEnd() } catch (_: Exception) {}
        notifyState()
    }
}
