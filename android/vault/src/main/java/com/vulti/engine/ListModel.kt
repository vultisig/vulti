// The vault list's search and sort (APP-UI.md: Name (default), Newest,
// Recently changed). Plain Kotlin so it is tested on the JVM.
package com.vulti.engine

import uniffi.vulti_ffi.Entry

enum class Sort(val label: String) {
    NAME("Name"),
    NEWEST("Newest"),
    RECENT("Recently changed"),
}

private val byName = compareBy<Entry>({ it.host.lowercase() }, { it.username.lowercase() }, { it.id })

/** Entries matching [query] (site or username, case-insensitive), in [sort] order. */
fun visibleEntries(entries: List<Entry>, query: String, sort: Sort): List<Entry> {
    val q = query.trim().lowercase()
    val matching = if (q.isEmpty()) entries else entries.filter {
        it.host.lowercase().contains(q) || it.username.lowercase().contains(q)
    }
    return when (sort) {
        Sort.NAME -> matching.sortedWith(byName)
        Sort.NEWEST -> matching.sortedWith(compareByDescending<Entry> { it.createdAt }.then(byName))
        Sort.RECENT -> matching.sortedWith(compareByDescending<Entry> { it.updatedAt }.then(byName))
    }
}

/** Banner text for pending saves, or null when there are none. */
fun pendingBanner(count: Int): String? = if (count == 0) null else "$count saved logins to review"

/** The entry a pending save's "Update" applies to: the first match. */
fun updateTarget(matches: List<String>): String? = matches.firstOrNull()
