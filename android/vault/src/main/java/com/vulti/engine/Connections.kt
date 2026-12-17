package com.vulti.engine

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The sessions open right now with the vault's other devices and with the
 * people it shares with (docs/APP-UI.md "Inbox"): who, and which way the
 * connection goes. Memory only: what the Inbox's "Connection" lines show.
 */
object Connections {
    /** [way]: "Wi-Fi" (the local network), "tailcat" or "iroh". */
    data class Peer(val name: String, val way: String)

    private val open = java.util.IdentityHashMap<Any, Peer>()
    /** Told (any thread) whenever a session opens, ends or is named. */
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** One line a device, by name; a device reached two ways is said once, the local network first. */
    fun now(): List<Peer> {
        val all = synchronized(open) { open.values.toList() }
        val byName = LinkedHashMap<String, Peer>()
        for (p in all) if (byName[p.name] == null || p.way == "Wi-Fi") byName[p.name] = p
        return byName.values.sortedBy { it.name.lowercase() }
    }

    fun set(session: Any, name: String, way: String) {
        if (name.isBlank()) return
        val peer = Peer(name, way)
        if (synchronized(open) { open.put(session, peer) } != peer) tell()
    }

    fun remove(session: Any) {
        if (synchronized(open) { open.remove(session) } != null) tell()
    }

    private fun tell() = listeners.forEach { try { it() } catch (_: Exception) {} }
}
