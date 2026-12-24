// What the vault list's screens show, and the core's index (`list_model.rs`) they ask for it.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.EntryIndex
import uniffi.vulti_ffi.IndexAsk
import uniffi.vulti_ffi.IndexKind
import uniffi.vulti_ffi.IndexPick
import uniffi.vulti_ffi.IndexPill
import uniffi.vulti_ffi.IndexSort
import uniffi.vulti_ffi.IndexView
import uniffi.vulti_ffi.VaultContents
import uniffi.vulti_ffi.entryIndex
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the Passwords side shows for one search, sort, filter and segment. */
class ListView(
    /** Nothing on this side at all, before the search and the filter. */
    val none: Boolean,
    /** The filter is there only while the vault holds a code or an item; without one it is All. */
    val withFiles: Boolean,
    val kind: Kind,
    val visible: List<Entry>,
    /** Long lists (APP-UI.md): Recent, letter sections, site rows and the index; otherwise one flat list. */
    val long: Boolean,
    val sections: List<ListSection>,
    val recent: List<Entry>,
    /** A flat list (a search, a short vault, a filter): its Recent first, each with the clock, then the rest. */
    val flat: List<Entry>,
    val recentIds: Set<String>,
    /** The filter's kinds and how many of each, when there is a filter. */
    val kindCounts: Map<Kind, Int>,
    /** Sort Label or Username: the groups, in order; null for any other sort. */
    val labels: List<LabelGroup>? = null,
) {
    override fun toString() = "ListView(${visible.size})"

    companion object { val EMPTY = ListView(true, false, Kind.ALL, emptyList(), false, emptyList(), emptyList(), emptyList(), emptySet(), emptyMap()) }
}

/**
 * The Passwords side of the entries of [folds]: files and notes are on the Files side, and a search here still
 * finds notes; the shared segment ([shared]) lists what other people get of every kind. [only]: a segment's own
 * set ([visibleEntries]); null for the whole vault. [used]: when entries were opened on this device.
 */
fun listView(folds: PasskeyFolds, query: String = "", sort: Sort = Sort.NAME, kind: Kind = Kind.ALL, only: Set<String>? = null,
             shared: Boolean = false, used: Map<String, Long> = emptyMap()): ListView =
    if (RustCore.list) folds.held.view(query, sort, kind, only, shared, used)
    else ListBefore.listView(folds.listed, query, sort, kind, only, shared, used)

/**
 * [entries] as the core lists them. The index is made at the first question, from what the core kept of the
 * vault state [number] (`VaultContents.list`), so no entry goes back to it; without one, from [entries].
 */
class HeldList private constructor(val entries: List<Entry>, private val number: ULong) {
    private var made: Pair<String, EntryIndex>? = null
    private var picked: Pair<Set<String>, IndexPick>? = null

    private val index: EntryIndex @Synchronized get() {
        // An item without a title is called, and sorted, by its kind in the app's language.
        val language = Words.language
        made?.let { if (it.first == language) return it.second }
        val words = Items.kinds.flatMap { it.types + it.name }.associateWith(::say).filter { it.key != it.value }
        picked = null
        return (entryIndex(number, words) ?: EntryIndex(entries, words)).also { made = language to it }
    }

    @Synchronized private fun pick(ids: Set<String>): IndexPick =
        picked?.takeIf { it.first == ids }?.second ?: index.pick(ids.toList()).also { picked = ids to it }

    /** Entries by the index's row numbers, looked up as they are read. */
    private inner class Rows(private val at: IntArray) : AbstractList<Entry>(), RandomAccess {
        override val size: Int get() = at.size
        override fun get(index: Int): Entry = entries[at[index]]
    }

    private fun numbers(b: ByteArray): IntArray = IntArray(b.size / 4).also { ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(it) }
    private fun rows(b: ByteArray): List<Entry> = if (b.isEmpty()) emptyList() else Rows(numbers(b))

    private fun ask(query: String, sort: Sort, kind: Kind, only: IndexPick?, pill: IndexPill?, used: Map<String, Long>): IndexView =
        index.view(IndexAsk(query, IndexSort.entries[sort.ordinal], IndexKind.entries[kind.ordinal], null, pill,
            used.mapValues { it.value.coerceAtLeast(0).toULong() }), only)

    fun view(query: String, sort: Sort, kind: Kind, only: Set<String>?, shared: Boolean, used: Map<String, Long>): ListView {
        val pill = if (shared) IndexPill.SHARED else if (only != null) IndexPill.DECOY else IndexPill.ALL
        val v = ask(query, sort, kind, only?.let(::pick), pill, used)
        val chosen = Kind.entries[v.kind.ordinal]
        val counts = if (!v.filter) emptyMap() else Kind.entries
            .filter { it != Kind.FILES && it != Kind.NOTES && (it.item == null || it == chosen || v.held[it.ordinal]) }
            .associateWith { v.counts[it.ordinal].toInt() }
        val visible = rows(v.rows)
        val recent = rows(v.recent)
        val labels = groups(v, sort)
        val flat = if (v.long || labels != null || recent.isEmpty()) visible else {
            val top = numbers(v.recent)
            Rows(top + numbers(v.rows).filter { it !in top })
        }
        return ListView(!v.held[Kind.ALL.ordinal] && !v.retired, v.filter, chosen, visible, v.long, sections(v), recent, flat,
            recent.mapTo(HashSet()) { it.id }, counts, labels)
    }

    private fun sections(v: IndexView): List<ListSection> {
        if (!v.long) return emptyList()
        val lines = numbers(v.lines)
        val sites = v.sites.associateBy { it.line.toInt() }
        var from = 0
        return v.letters.mapIndexed { i, letter ->
            val to = from + v.letterLines[i].toInt()
            val rows = (from until to).map { n -> sites[n]?.let { ListRow.Site(it.shown, rows(it.logins)) } ?: ListRow.One(entries[lines[n]]) }
            from = to
            ListSection(letter.toString(), rows)
        }
    }

    private fun groups(v: IndexView, sort: Sort): List<LabelGroup>? {
        if (sort != Sort.LABEL && sort != Sort.USERNAME) return null
        val all = rows(v.rows)
        var from = 0
        return v.groups.map { g ->
            val rows = all.subList(from, from + g.count.toInt())
            from += g.count.toInt()
            LabelGroup(g.key, rows, if (sort == Sort.LABEL) null else g.name.ifEmpty { NO_USERNAME })
        }
    }

    /** As [entries] are, whatever side they are on: [visibleEntries], and the rest under their old names. */
    fun visible(query: String, sort: Sort, kind: Kind, only: Set<String>?): List<Entry> =
        rows(ask(query, sort, kind, only?.let(::pick), null, emptyMap()).rows)
    fun sections(): List<ListSection> = sections(ask("", Sort.NAME, Kind.ALL, null, null, emptyMap()))
    fun groups(sort: Sort): List<LabelGroup> =
        groups(ask("", sort, Kind.ALL, pick(entries.mapTo(HashSet()) { it.id }), null, emptyMap()), sort).orEmpty()
    /** Each passkey shown with a login, and the login. */
    fun passkeys(): List<Pair<Entry, Entry>> = index.passkeys().map { entries[it.passkey.toInt()] to entries[it.login.toInt()] }
    fun site(host: String, used: Map<String, Long>): List<Entry> = rows(index.site(host, used.mapValues { it.value.coerceAtLeast(0).toULong() }))

    /** Every folder, in the order a menu shows them. */
    fun folders(extra: Set<String>): Set<String> = index.folders(extra.toList()).toCollection(LinkedHashSet())
    fun filesIn(folder: String): List<Entry> = rows(index.filesIn(folder))
    fun countIn(folder: String): Int = index.countIn(folder).toInt()
    fun filesFound(query: String): List<Entry> = rows(index.filesFound(query))
    fun movedFiles(from: String, to: String): List<Entry> = index.moved(from, to).map { FileTree.placed(entries[it.row.toInt()], it.folder) }

    companion object {
        /** The last ones made, while something holds them: a list of entries is asked about many times. */
        private val last = ArrayDeque<WeakReference<HeldList>>()

        fun of(c: VaultContents): HeldList = of(c.entries, c.list)
        fun of(entries: List<Entry>): HeldList = of(entries, 0uL)

        @Synchronized private fun of(entries: List<Entry>, number: ULong): HeldList {
            last.removeAll { it.get() == null }
            last.firstNotNullOfOrNull { r -> r.get()?.takeIf { it.entries === entries } }?.let { return it }
            return HeldList(entries, number).also {
                last.addFirst(WeakReference(it))
                while (last.size > 4) last.removeLast()
            }
        }
    }
}
