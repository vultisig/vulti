// The Sharing pane's kinds, switches and counts (APP-PROTOCOL.md "Sharing",
// "State"): what every app shows, worked out from the core alone
// (`shareKinds`, `shareableKinds`, `sharedLogins`).
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.ShareKind
import uniffi.vulti_ffi.SharedState
import uniffi.vulti_ffi.shareKinds
import uniffi.vulti_ffi.shareableKinds
import uniffi.vulti_ffi.sharedIds
import uniffi.vulti_ffi.sharedLogins

object Sharing {
    /** The kinds that can be shared, in the order the pane lists them. */
    val KINDS: List<ShareKind> by lazy { shareKinds() }

    /** The kinds whose switch is their string in `kinds`: all but "login", whose switch is `all`. */
    val WHOLE: List<String> by lazy { KINDS.map { it.kind }.filter { it != "login" } }

    /** The kind's switch. */
    fun kindOn(s: SharedState?, kind: String): Boolean = s != null && (if (kind == "login") s.all else kind in s.kinds)

    /** Everything: on exactly when Logins and each of the other kinds are on. */
    fun everything(s: SharedState?): Boolean = s != null && s.all && WHOLE.all { it in s.kinds }

    /** One row of the pane: "[shared] of [total] shared", or "None yet" when [total] is 0. */
    data class Row(val kind: String, val name: String, val plural: String, val shared: Int, val total: Int, val on: Boolean) {
        val line: String get() = if (total == 0) tr("None yet") else tr("{0} of {1} shared", shared, total)
    }

    /** What the pane and every "Shared" control read: made once per contents. */
    class View(
        /** Entry id to its kind, for every entry that can be shared; an entry not here gets no Share control. */
        val kinds: Map<String, String>,
        /** Ids of what members get now. */
        val shared: Set<String>,
        val state: SharedState?,
    ) {
        val rows: List<Row> = KINDS.map { k ->
            val ids = kinds.filterValues { it == k.kind }.keys
            Row(k.kind, say(k.name), say(k.plural), ids.count { it in shared }, ids.size, kindOn(state, k.kind))
        }
        val everything: Boolean get() = everything(state)

        /** The entry can be shared at all. */
        fun canShare(id: String): Boolean = id in kinds

        /** The entry's kind is switched on: it is shared whatever `ids` says, and its control shows on and disabled. */
        fun byKind(id: String): Boolean = kinds[id]?.let { kindOn(state, it) } == true
    }

    /** [entries] must be the vault's whole `contents.entries`, never a filtered list. */
    fun view(state: SharedState?, entries: List<Entry>): View = View(
        shareableKinds(entries),
        state?.let { s -> sharedIds(s, entries).toSet() }.orEmpty(),
        state,
    )
}
