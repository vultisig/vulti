package com.vulti.engine

/**
 * Who has joined a setup or Add device run so far, for the three-dot
 * picture (docs/APP-UI.md "Joining"). Every device taking part keeps one;
 * it learns the others' names from `assigned` and `roster`
 * (docs/APP-PROTOCOL.md). Names are optional on the wire.
 */
data class JoinProgress(
    /** The devices that have joined, by id, with their names. */
    val joined: Map<Int, String> = emptyMap(),
    /** Add device: the new device's id; its lines fill only when [complete]. */
    val newcomer: Int? = null,
    val complete: Boolean = false,
    /** The vault's devices: 3, or 2 for a two-device setup (two dots, one line). */
    val devices: Int = 3,
) {
    /** A line is filled when both ends have joined, the new device's once the run is complete. */
    fun edge(a: Int, b: Int): Boolean {
        if (a !in joined || b !in joined) return false
        val n = newcomer
        if (n != null && (a == n || b == n)) return complete
        return true
    }

    fun with(id: Int, name: String?) = copy(joined = joined + (id to (clean(name) ?: joined[id] ?: roleName(id))))

    fun merging(names: Map<Int, String>) = copy(joined = joined + names)

    fun completed() = copy(complete = true)

    /** The names other devices actually sent (a fallback name is not one), to keep in the vault state. */
    fun heard(except: Int): Map<Int, String> = joined.filter { it.key != except && it.value != roleName(it.key) }

    companion object {
        /** `"names"` on the wire: `{"1": "Mac", ...}`. */
        fun wire(names: Map<Int, String>): Map<String, String> = names.mapKeys { it.key.toString() }

        /** Ids 1 to 3 only, each name trimmed; anything else is dropped. */
        fun parse(any: Any?): Map<Int, String> {
            val m = any as? Map<*, *> ?: return emptyMap()
            val out = mutableMapOf<Int, String>()
            for ((k, v) in m) {
                val id = (k as? String)?.toIntOrNull() ?: continue
                if (id !in 1..3) continue
                out[id] = clean(v as? String) ?: continue
            }
            return out
        }

        /** Trimmed and capped, like the Mac's `DeviceNames.clean`; null if empty. */
        fun clean(s: String?): String? = s?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
    }
}
