package com.vulti.engine

/**
 * Who has joined a run that pairs the vault's devices so far (setup, Add
 * device, Export emergency key, Rename vault), for the joining steps
 * (docs/APP-UI.md "Joining"). Every device taking part keeps one;
 * it learns the others' names from `assigned` and `roster`
 * (docs/APP-PROTOCOL.md). Names are optional on the wire.
 */
data class JoinProgress(
    /** The devices that have joined, by id, with their names. */
    val joined: Map<Int, String> = emptyMap(),
    /** Add device: the new device's id; its lines fill only when [complete]. */
    val newcomer: Int? = null,
    val complete: Boolean = false,
    /** The vault's devices: 3, or 2 for a two-device setup (two steps). */
    val devices: Int = 3,
    /** The devices taking part, in id order, when not 1 to [devices] (a vault whose ids are 1 and 3). */
    val members: List<Int> = emptyList(),
    /**
     * Names to show before a device joins: the vault's own devices in a run
     * that needs all of them (Export emergency key, Rename vault). Never set
     * in Add device, whose lost device's name is not shown.
     */
    val known: Map<Int, String> = emptyMap(),
    /**
     * The new device, while the vault's records come in from the host: how
     * many of the parts have arrived (got, of). Null from a host that sends
     * no count, and once the run is complete.
     */
    val received: Pair<Int, Int>? = null,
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

    fun completed() = copy(complete = true, received = null)

    /** Every device taking part has joined: the rest of the run is under way. */
    fun allJoined(): JoinProgress = merging((members.ifEmpty { (1..devices).toList() }).filter { it !in joined }.associateWith { known[it] ?: roleName(it) })

    /** The names other devices actually sent (a fallback name is not one), to keep in the vault state. */
    fun heard(except: Int): Map<Int, String> = joined.filter { it.key != except && it.value != roleName(it.key) }

    /** One step of the run as the joining screens list it: a device. */
    data class Step(val title: String, val detail: String, val state: State) {
        enum class State { DONE, NOW, NEXT }
    }

    /**
     * The run as steps, one per device: the vault's devices in id order, a
     * new device (Add device) last. A device is done once it has joined (the
     * new one once its key pieces are handed out); the first that is not is
     * the step under way. Before it joins a device goes by its place
     * ("Second device"), or "New device", so a lost device's name is never shown.
     */
    fun steps(): List<Step> {
        val order = (members.ifEmpty { (1..devices).toList() }).filter { it != newcomer } + listOfNotNull(newcomer)
        val places = listOf(tr("First device"), tr("Second device"), tr("Third device"))
        var current = false
        return order.mapIndexed { i, id ->
            val isNew = id == newcomer
            val name = joined[id]
            val done = name != null && (!isNew || complete)
            val state = if (done) Step.State.DONE else if (current) Step.State.NEXT else Step.State.NOW
            if (!done) current = true
            val title = (name ?: known[id])?.let(::shownDevice) ?: if (isNew) tr("New device") else places[minOf(i, 2)]
            val detail = when (state) {
                Step.State.DONE -> if (isNew) tr("Added") else tr("Joined")
                Step.State.NOW -> when {
                    name == null -> tr("Waiting to join")
                    isNew && received != null -> tr("Receiving the vault, part {0} of {1}", received.first, received.second)
                    else -> tr("Receiving its key pieces")
                }
                Step.State.NEXT -> ""
            }
            Step(title, detail, state)
        }
    }

    /** Steps done, for the progress bar. */
    fun stepsDone(): Int = steps().count { it.state == Step.State.DONE }

    companion object {
        /**
         * The steps of a run that needs every device of the vault (Export
         * emergency key, Rename vault): its devices, by the names it keeps.
         */
        fun pairing(state: VaultState): JoinProgress {
            val ids = try { state.devices() } catch (e: Exception) { state.roster.keys.filter { it in 1..3 }.sorted() }
            return JoinProgress(devices = ids.size, members = ids, known = state.names)
        }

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
