// The vault list as it was written in Kotlin: what the engine answers with [RustCore.list] off, and what the
// core's (`list_model.rs`) is compared with (ListTest). To go once the core's has shipped.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.folderPath
import uniffi.vulti_ffi.itemSearchText
import uniffi.vulti_ffi.labelMenu
import java.util.Locale

/** The options the filter lists: the login kinds always, an item kind only while the vault holds one (or it is chosen). */
fun shownKinds(entries: List<Entry>, current: Kind): List<Kind> =
    Kind.entries.filter { k -> k.item == null || k == current || entries.any(k::matches) }

/**
 * What the Passwords side lists of [entries], before its search, sort and filter: files and notes are on the
 * Files side, and a search here still finds notes; the shared segment ([shared]) lists what other people get
 * of every kind, files and notes too.
 */
fun passwordsSide(entries: List<Entry>, query: String, shared: Boolean): List<Entry> =
    entries.filter { shared || it.file == null && (query.isNotBlank() || !FileTree.isNote(it)) }

/** How many of [entries] the filter [kind] shows, in a pill's own set [only] ([visibleEntries]). */
fun kindCount(entries: List<Entry>, kind: Kind, only: Set<String>?): Int =
    if (only == null) entries.count(kind::matches) else entries.count { it.id in only && kind.matches(unretired(it)) }

/** [e] as if not retired: in a pill's own set (the decoy's) a retired login is listed by its kind like any other. */
private fun unretired(e: Entry): Entry = if (e.retiredAt > 0uL) e.copy(retiredAt = 0uL) else e

/** The filter is offered only when there is more than one kind to choose from. */
fun hasFiles(entries: List<Entry>): Boolean = entries.any { it.retiredAt == 0uL && (it.file != null || it.totp != null || it.item != null) }

object ListBefore {
    fun passkeys(entries: List<Entry>): List<Pair<Entry, Entry>> {
        val byId = entries.associateBy { it.id }
        return uniffi.vulti_ffi.passkeyFolds(entries).mapNotNull { f -> byId[f.passkey]?.let { p -> byId[f.login]?.let { p to it } } }
    }

    /** What Name order goes by: a file's label, an item's title, a login's site. */
    private fun nameOf(e: Entry): String = Sites.fold(titleOf(e))

    /** An entry with what Name order compares, made once: an item's title comes from the core each time it is asked for. */
    private class Named(val e: Entry) {
        val name = nameOf(e)
        val username = Sites.fold(e.username)
    }

    private val byName = compareBy<Named>({ it.name }, { it.username }, { it.e.id })

    /** In Name order; with [newest], the latest of that time first and Name order within one time. */
    private fun List<Entry>.ordered(newest: ((Entry) -> ULong)? = null): List<Entry> =
        map(::Named).sortedWith(if (newest == null) byName else compareByDescending<Named> { newest(it.e) }.then(byName)).map { it.e }

    fun visibleEntries(entries: List<Entry>, query: String, sort: Sort, kind: Kind = Kind.ALL, only: Set<String>? = null): List<Entry> {
        val q = Sites.fold(Sites.trim(query))
        val shown = if (only == null) entries else entries.filter { it.id in only }
        // In a pill's own set (the decoy's, with "Use retired logins as decoy") a retired login
        // is listed by its kind like any other: that is what the decoy shows.
        val ofKind = if (sort == Sort.RETIRED) shown.filter { it.retiredAt > 0uL }
            else if (only != null) shown.filter { kind.matches(unretired(it)) }
            else shown.filter(kind::matches)
        // A number searched for matches a 2FA number however it is spaced.
        val qDigits = q.filter { it.isDigit() }
        val byNumber = qDigits.length >= 4 && q.all { it.isDigit() || it in " +-()." }
        val matching = if (q.isEmpty()) ofKind else ofKind.filter { e ->
            val f = e.file
            val item = e.item
            if (f != null) Sites.fold(f.label).contains(q) || Sites.fold(f.name).contains(q)
            else if (item != null) Sites.fold(itemSearchText(item)).contains(q) || Sites.fold(e.notes).contains(q)
            else rootName(e.host).contains(q) || (q.contains('.') && Sites.fold(shownSite(e.host)).startsWith(q)) || Sites.fold(e.username).contains(q) ||
                e.secondFactor?.detail.orEmpty().let { d ->
                    Sites.fold(d).contains(q) || (byNumber && d.filter { it.isDigit() }.contains(qDigits)) }
        }
        return when (sort) {
            Sort.NAME -> matching.ordered()
            Sort.NEWEST -> matching.ordered { it.createdAt }
            Sort.RECENT -> matching.ordered { it.updatedAt }
            Sort.LABEL -> labelGroups(matching).flatMap { it.entries }
            Sort.USERNAME -> usernameGroups(matching).flatMap { it.entries }
            Sort.RETIRED -> matching.ordered { it.retiredAt }
        }
    }

    fun usernameGroups(entries: List<Entry>): List<LabelGroup> {
        val key = { e: Entry -> if (e.file == null && e.item == null) Sites.fold(Sites.trim(e.username)) else "" }
        val by = entries.groupBy(key)
        val named = by.keys.filter { it.isNotEmpty() }.sorted().map { k ->
            val rows = by.getValue(k).ordered()
            LabelGroup("user:$k", rows, Sites.trim(rows.first().username))
        }
        return named + listOfNotNull(by[""]?.let { LabelGroup("user:", it.ordered(), NO_USERNAME) })
    }

    fun labelGroups(entries: List<Entry>): List<LabelGroup> {
        // The user's own labels group whatever their case ("Kids" and "kids" are one).
        val menu = labelMenu(entries.map(::labelOf))
        val places = HashMap<String, Int>()
        val by = entries.groupBy { e -> labelOf(e).let { l -> places.getOrPut(l) { labelPlace(l, menu) } } }
        return (menu + "").mapIndexedNotNull { i, l -> by[i]?.let { LabelGroup(l, it.ordered()) } }
    }

    /**
     * [label]'s place in [menu], a menu made with it: itself, or the one the menu kept for it. Which of two labels
     * are one is the core's to say (`labelMenu` keeps one of them), never this platform's idea of upper and lower
     * case: a login under a label the menu does not have would be in no group at all. No label, the last place,
     * for none, and for a label the core gives no place.
     */
    private fun labelPlace(label: String, menu: List<String>): Int {
        if (label.isEmpty()) return menu.size
        menu.indexOf(label).let { if (it >= 0) return it }
        return menu.indexOfFirst { it !in LOGIN_LABELS && labelMenu(listOf(it, label)).size == LOGIN_LABELS.size + 1 }.let { if (it >= 0) it else menu.size }
    }

    fun letterOf(title: String): String {
        val folded = java.text.Normalizer.normalize(title.trim(), java.text.Normalizer.Form.NFKD)
            .replace(Regex("\\p{M}+"), "").uppercase(Locale.ROOT)
        val c = folded.firstOrNull() ?: return "#"
        return if (c in 'A'..'Z') c.toString() else "#"
    }

    /** A login (not a file or an item) with a site: what site rows group. */
    fun groupable(e: Entry): Boolean = e.file == null && e.item == null && e.host.isNotEmpty()

    private val byUsername = compareBy<Entry>({ Sites.fold(it.username) }, { it.id })

    fun sections(byName: List<Entry>): List<ListSection> {
        val bySite = byName.filter(::groupable).groupBy { rootSiteKey(it.host) }
        val rows = LinkedHashMap<String, MutableList<ListRow>>()
        val placed = HashSet<String>()
        for (e in byName) {
            val letter = letterOf(titleOf(e))
            val same = if (groupable(e)) bySite[rootSiteKey(e.host)] else null
            val row = if (same != null && same.size > 1) {
                if (!placed.add(rootSiteKey(e.host))) continue
                ListRow.Site(shownSite(e.host), same.sortedWith(byUsername))
            } else ListRow.One(e)
            rows.getOrPut(letter) { mutableListOf() } += row
        }
        return rows.keys.sortedWith(compareBy<String>({ it != "#" }, { it })).map { ListSection(it, rows.getValue(it)) }
    }

    fun siteLogins(entries: List<Entry>, host: String, used: Map<String, Long> = emptyMap()): List<Entry> =
        entries.filter { groupable(it) && it.retiredAt == 0uL && rootSiteKey(it.host) == rootSiteKey(host) }
            .sortedWith(compareByDescending<Entry> { used[it.id] ?: -1L }.then(byUsername))

    fun fileSize(bytes: Long): String = when {
        bytes < 1000 -> "$bytes B"
        bytes < 999_500 -> "${(bytes + 500) / 1000} KB"
        else -> ((bytes / 50_000 + 1) / 2).let { tenths -> "${tenths / 10}${Words.decimalPoint}${tenths % 10} MB" }
    }

    fun listView(all: List<Entry>, query: String, sort: Sort, chosen: Kind, only: Set<String>?, shared: Boolean, used: Map<String, Long>): ListView {
        val logins = passwordsSide(all, query, shared)
        val withFiles = hasFiles(logins)
        val kind = if (withFiles && chosen != Kind.FILES && chosen != Kind.NOTES) chosen else Kind.ALL
        val visible = visibleEntries(logins, query, sort, kind, only)
        val long = isLongList(sort, query, wholeVault = only == null)
        val counts = if (!withFiles) emptyMap() else shownKinds(logins, kind).filter { it != Kind.FILES && it != Kind.NOTES }
            .associateWith { k -> kindCount(logins, k, only) }
        // Sort Retired has no Recent group: its rows are all under Retired.
        val recent = if (sort == Sort.RETIRED) emptyList() else recentOf(visible, used)
        // Sort Label: the groups in their order, Recent not moved out of them (its rows keep the clock).
        val labels = when (sort) {
            Sort.LABEL -> labelGroups(visible)
            Sort.USERNAME -> usernameGroups(visible)
            else -> null
        }
        return ListView(logins.isEmpty(), withFiles, kind, visible, long, if (long) sections(visible) else emptyList(), recent,
            if (long || labels != null || sort == Sort.RETIRED) visible else recentFirst(visible, recent), recent.mapTo(HashSet()) { it.id }, counts, labels)
    }

    /** [FileTree]'s, as they were. */
    object Tree {
        private fun folder(e: Entry) = FileTree.folder(e)
        private fun label(e: Entry) = FileTree.label(e)
        private fun parent(path: String) = FileTree.parent(path)
        private fun name(path: String) = FileTree.name(path)

        private val byLabel = compareBy<Entry, String>(String.CASE_INSENSITIVE_ORDER) { label(it) }.thenBy { it.id }

        /**
         * Folder names whatever their case; of two alike but for case, the one
         * with a small letter first ("taxes", "Taxes"), as on Apple. Never a tie:
         * the names come from a set, whose own order means nothing.
         */
        private val byName: Comparator<String> = String.CASE_INSENSITIVE_ORDER.then { a, b ->
            val i = a.indices.firstOrNull { it >= b.length || a[it] != b[it] }
            if (i == null || i >= b.length) a.length - b.length
            else compareValuesBy(a[i], b[i], { if (it.isLowerCase()) 0 else if (it.isTitleCase()) 1 else 2 }, { it })
        }

        /** The live files and notes. */
        fun files(entries: List<Entry>): List<Entry> = entries.filter { folder(it) != null && !it.deleted }

        fun folders(entries: List<Entry>, extra: Set<String> = emptySet()): Set<String> {
            val all = HashSet<String>()
            for (start in files(entries).map { folder(it)!! } + extra) {
                var p = start
                while (p.isNotEmpty() && all.add(p)) p = parent(p)
            }
            return all
        }

        fun subfolders(folder: String, folders: Set<String>): List<String> =
            folders.filter { it.isNotEmpty() && parent(it) == folder }.sortedWith(compareBy(byName, ::name))

        fun filesIn(folder: String, entries: List<Entry>): List<Entry> =
            files(entries).filter { folder(it) == folder }.sortedWith(byLabel)

        /** True when [path] is [folder] or inside it. */
        fun within(path: String, folder: String): Boolean = folder.isEmpty() || path == folder || path.startsWith("$folder/")

        fun count(folder: String, entries: List<Entry>): Int = files(entries).count { within(folder(it)!!, folder) }

        fun moved(path: String, from: String, to: String): String =
            if (from.isEmpty() || !within(path, from)) path else folderPath(to + path.substring(from.length))

        fun movedFiles(entries: List<Entry>, from: String, to: String): List<Entry> = files(entries).mapNotNull { e ->
            val old = folder(e)!!
            val new = moved(old, from, to)
            if (new == old) null else FileTree.placed(e, new)
        }

        fun search(entries: List<Entry>, query: String): List<Entry> {
            val q = Sites.fold(Sites.trim(query))
            return files(entries).filter {
                q.isEmpty() || Sites.fold(label(it)).contains(q) || Sites.fold(it.file?.name ?: it.notes).contains(q) ||
                    Sites.fold(folder(it)!!).contains(q)
            }.sortedWith(byLabel)
        }

        fun named(parent: String, name: String, folders: Set<String>, same: String? = null): String? {
            val path = FileTree.join(parent, name.replace('/', '-'))
            if (path.isEmpty() || parent(path) != parent) return null
            return if (path == same || path !in folders) path else null
        }

        fun inOrder(folders: Set<String>): List<String> = folders.sortedWith(byName)
    }
}
