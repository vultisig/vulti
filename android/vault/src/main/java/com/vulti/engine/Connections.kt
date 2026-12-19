package com.vulti.engine

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The sessions open right now with the vault's other devices and with the
 * people it shares with (docs/APP-UI.md "Inbox"): who, and which way the
 * connection goes. Memory only: what the Inbox's "Connection" lines show.
 */
object Connections {
    /** [way]: how it goes now ([FrameConnection.routeName]): "local", "direct" or "relay". The session says again when it changes. */
    data class Peer(val name: String, val way: String)

    private val open = java.util.IdentityHashMap<Any, Peer>()
    /** Told (any thread) whenever a session opens, ends or is named. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** One line a device, by name; a device reached two ways is said once: local before direct before relay. */
    fun now(): List<Peer> {
        val all = synchronized(open) { open.values.toList() }
        val byName = LinkedHashMap<String, Peer>()
        fun rank(way: String) = if (way == "local") 0 else if (way == "direct") 1 else 2
        for (p in all) if (byName[p.name]?.let { rank(p.way) < rank(it.way) } != false) byName[p.name] = p
        return byName.values.sortedBy { it.name.lowercase() }
    }

    fun set(session: Any, name: String, way: String) {
        if (name.isBlank()) return
        val peer = Peer(name, way)
        if (synchronized(open) { open.put(session, peer) } != peer) tell()
    }

    /**
     * What became of the last try to reach a device this one keeps dialing
     * and has no session with: the Inbox says why it is not connected.
     * [TRYING]: a dial is out now. [NO_ANSWER]: neither tailcat nor iroh got
     * through (Vulti is not open there, or it has no network). [REFUSED]: it
     * answered and would not open a session. [FAILED]: it answered and the
     * session did not open. [ENDED]: a session opened and has ended since.
     * [NO_ADDRESS]: this device has no address for it yet, so only the local
     * network can find it.
     */
    enum class Attempt { TRYING, NO_ANSWER, REFUSED, FAILED, ENDED, NO_ADDRESS }

    /** [key]: the device's id in the roster (a member's owner devices above 1000). [name]: null when nothing has said it. */
    data class Waiting(val key: Int, val name: String?, val attempt: Attempt, val atMs: Long)

    private class Tried(val identity: String?, val name: String?, val attempt: Attempt, val atMs: Long)
    private val attempts = java.util.TreeMap<Int, Tried>()
    private val names = HashMap<String, String>()

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** The devices this one keeps trying and has no session with, by id. One whose name has an open session (found another way) is left out. */
    fun waiting(): List<Waiting> = synchronized(open) {
        val connected = open.values.map { it.name }.toSet()
        attempts.mapNotNull { (key, t) ->
            val name = t.identity?.let { names[it] } ?: t.name
            if (name != null && name in connected) null else Waiting(key, name, t.attempt, t.atMs)
        }
    }

    /** A session with [identity] said its name: kept for this run, for [waiting]. */
    fun learn(identity: ByteArray, name: String) {
        if (name.isBlank()) return
        if (synchronized(open) { names.put(hex(identity), name) } != name) tell()
    }

    /** [name]: what the caller knows the device as (the vault's own name for it, while unlocked). */
    fun attempt(key: Int, identity: ByteArray?, name: String?, attempt: Attempt) {
        val changed = synchronized(open) {
            val old = attempts[key]
            if (old != null && old.attempt == attempt && (attempt == Attempt.NO_ADDRESS || attempt == Attempt.TRYING)) false
            else { attempts[key] = Tried(identity?.let { hex(it) }, name, attempt, System.currentTimeMillis()); true }
        }
        if (changed) tell()
    }

    /** Device [key] has a session: nothing to say of tries. */
    fun settled(key: Int) {
        if (synchronized(open) { attempts.remove(key) } != null) tell()
    }

    /** Only [keys] are still tried (the roster changed, or dialing stopped). */
    fun keepAttempts(keys: Set<Int>) {
        if (synchronized(open) { attempts.keys.retainAll(keys) }) tell()
    }

    fun remove(session: Any) {
        if (synchronized(open) { open.remove(session) } != null) tell()
    }

    private fun tell() = listeners.forEach { try { it() } catch (_: Exception) {} }
}
