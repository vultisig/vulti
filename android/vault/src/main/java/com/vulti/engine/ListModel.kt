// The vault list's search, sort and filter (APP-UI.md: Name (default),
// Newest, Recently changed; Passwords, Files, 2FA, the item kinds, All) and
// the words a file is shown with. Plain Kotlin so it is tested on the JVM.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FileRef
import uniffi.vulti_ffi.folderPath
import uniffi.vulti_ffi.itemSearchText
import uniffi.vulti_ffi.labelMenu
import uniffi.vulti_ffi.loginLabelName
import uniffi.vulti_ffi.loginLabels
import uniffi.vulti_ffi.normalizeHost
import java.util.Locale

enum class Sort(private val en: String) {
    NAME(shown("Name")),
    NEWEST(shown("Newest")),
    RECENT(shown("Recently changed")),
    /** Grouped by label ([labelGroups]), Name order in each group. */
    LABEL(shown("Label")),
    /** Grouped by username ([usernameGroups]): each email, number or name A to Z, No username last. */
    USERNAME(shown("Username")),
    /** Retired logins (SPEC.md 6.28), newest retired first, and nothing else: the only place they are listed. */
    RETIRED(shown("Retired"));

    val label: String get() = say(en)
}

/** The sorts the menu lists: Retired only while [entries] hold a retired login (or it is [current]). */
fun shownSorts(entries: List<Entry>, current: Sort): List<Sort> =
    Sort.entries.filter { it != Sort.RETIRED || current == Sort.RETIRED || entries.any { e -> e.retiredAt > 0uL } }

/** A retired login's tag in the list: "retired 3 Dec 2026". */
fun retiredTag(at: ULong): String =
    tr("retired {0}", java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(at.toLong() * 1000)))

/** Under sort Retired's group. */
val RETIRED_NOTE: String get() = tr("Retired logins stay out of the list, Get and AutoFill. Open one to restore it.")

/**
 * The filter beside the sort menu, shown when the vault holds a file, a
 * one-time code or an item. [item]: the item kind an option shows.
 */
enum class Kind(private val en: String, val item: String? = null) {
    PASSWORDS(shown("Passwords")),
    FILES(shown("Files")),
    CODES(shown("2FA")),
    CARDS(shown("Cards"), "card"),
    IDS(shown("IDs"), "identity"),
    WIFI(shown("Wi-Fi"), "wifi"),
    NOTES(shown("Notes"), "note"),
    /** Secret keys: private keys, API keys, seed phrases and SSH keys (an item kind's `group`). */
    SECRETS(shown("Secret keys"), "secret"),
    ALL(shown("All"));

    val label: String get() = say(en)

    /** A login with a password (a code alone is 2FA only), a file, anything with a 2FA (a one-time code, or a second factor that goes elsewhere), or an item of one kind. A retired login is none of them: only sort Retired lists it. */
    fun matches(e: Entry): Boolean = e.retiredAt == 0uL && when (this) {
        ALL -> true
        PASSWORDS -> e.file == null && e.item == null && !(e.password.isEmpty() && e.username.isEmpty() && e.totp != null)
        FILES -> e.file != null
        CODES -> e.totp != null || (e.secondFactor != null && e.file == null && e.item == null)
        else -> e.item?.let { Items.kind(it.kind)?.group ?: it.kind } == item
    }
}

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

/** What a row is called: a file's label, an item's title, a login's site. */
fun titleOf(e: Entry): String = e.file?.label ?: e.item?.let(Items::title) ?: shownSite(e.host)

/**
 * A site without a leading "www." (what a new login is stored as, and what
 * an import tells duplicates by). "www.com" stays as it is.
 */
fun withoutWww(host: String): String =
    if (host.startsWith("www.", ignoreCase = true) && host.substring(4).contains('.')) host.substring(4) else host

private val roots = java.util.concurrent.ConcurrentHashMap<String, String>()

/**
 * A stored site as the list names, sorts and groups it: its registrable
 * domain (the core's `normalizeHost`, by the public suffix list), so
 * "beta.foreflight.com" is "foreflight.com", under F, with the site's other
 * logins. Anything that is not a domain (an address, "localhost") is shown
 * without a leading "www.".
 */
fun shownSite(host: String): String {
    if (host.isEmpty()) return host
    roots[host]?.let { return it }
    val root = try { normalizeHost(host) } catch (e: Exception) { withoutWww(host) }
    if (roots.size > 50_000) roots.clear()
    roots[host] = root
    return root
}

/**
 * What search matches a login's site by: its root name, the registrable
 * domain without its public suffix ("beta.foreflight.com" -> "foreflight",
 * "login.bbc.co.uk" -> "bbc"), so neither a subdomain nor ".com" finds it.
 * An address or "localhost" is matched whole. A query with a dot also
 * matches the start of the registrable domain ("foreflight.com").
 */
fun rootName(host: String): String {
    val r = Sites.fold(shownSite(host))
    if (r.contains(':') || r.split('.').all { p -> p.all { it.isDigit() } }) return r
    return r.substringBefore('.')
}

/** The key site rows group logins by, and an import tells duplicates by: one registrable domain. */
fun rootSiteKey(host: String): String = Sites.lower(shownSite(host))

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

/**
 * Entries of [kind] matching [query], in [sort] order. A login matches on its
 * site's root name ([rootName]), username or the address or number its 2FA goes to (a number with any spacing),
 * never its notes; a file on its label or file name; an item on its title, kind, fields that are not secret
 * and notes; case-insensitive.
 * [only]: the "decoy" segment of the filter pill, the ids that are in the
 * decoy; null shows everything. Search, sort and kind apply within either.
 * Retired logins only with [Sort.RETIRED], and then nothing else, whatever [kind];
 * and in [only] (the decoy shows them with "Use retired logins as decoy").
 */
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

// ------------------------------------------------------------- login page

/**
 * [e]'s login page as it is shown and edited: what the core would store today for it, so the address a browser would
 * open. One stored by an earlier version may carry a session's id or token; that is never put on screen. Null without one.
 */
fun shownPage(e: Entry): String? = e.loginUrl?.let { try { uniffi.vulti_ffi.normalizeLoginUrl(it, Sites.clean(e.host)) } catch (x: Exception) { null } }

/** Where an AI agent is told to start for [e]: [shownPage] when it is on the login's own site, else the site's root; never the stored text. */
fun agentPage(e: Entry): String? {
    fun site(s: String): String? = try { normalizeHost(Sites.clean(s)) } catch (x: Exception) { null }
    return shownPage(e)?.takeIf { p -> site(e.host).let { it != null && it == site(p) } } ?: uniffi.vulti_ffi.changePasswordUrl(e.host)
}

// ----------------------------------------------------------------- labels

/** The built-in labels in menu order (`loginLabels`: "finance" … "other"). */
val LOGIN_LABELS: List<String> by lazy { loginLabels() }

/** The open vault's labels, the user's own among them: what the Label menus offer (set with its contents). */
object LabelChoices {
    @Volatile var inUse: List<String> = emptyList()

    /** The menu: the built-ins, the user's own (A to Z), Other (`labelMenu`). */
    fun menu(): List<String> = labelMenu(inUse)
}

/** The group a row goes under with sort Label: a login's label, built-in or the user's own; "" (No label) for a file or an item. */
fun labelOf(e: Entry): String = if (e.file == null && e.item == null) e.label else ""

/**
 * One group of sort Label or Username: [label] its key ("" for No label;
 * "user:" and the lowercased username for sort Username), its [name], its
 * rows in Name order.
 */
class LabelGroup(val label: String, val entries: List<Entry>, private val heading: String? = null) {
    val name: String get() = heading ?: if (label.isEmpty() || label in LOGIN_LABELS) say(loginLabelName(label)) else loginLabelName(label)
    override fun toString() = "LabelGroup($label, ${entries.size})"
}

/** The groups for [sort]: by label or by username; null for a sort without groups. */
fun groupsFor(sort: Sort, entries: List<Entry>): List<LabelGroup>? = when (sort) {
    Sort.LABEL -> labelGroups(entries)
    Sort.USERNAME -> usernameGroups(entries)
    else -> null
}

/** Sort Username's heading for logins with none. */
val NO_USERNAME: String get() = tr("No username")

/**
 * [entries] grouped by username, so the logins on one email, number or
 * name sit together: one group a username whatever its case or spaces,
 * headed as its first login has it, A to Z; then No username (a file or an
 * item too); Name order inside; no empty group.
 */
fun usernameGroups(entries: List<Entry>): List<LabelGroup> {
    val key = { e: Entry -> if (e.file == null && e.item == null) Sites.fold(Sites.trim(e.username)) else "" }
    val by = entries.groupBy(key)
    val named = by.keys.filter { it.isNotEmpty() }.sorted().map { k ->
        val rows = by.getValue(k).ordered()
        LabelGroup("user:$k", rows, Sites.trim(rows.first().username))
    }
    return named + listOfNotNull(by[""]?.let { LabelGroup("user:", it.ordered(), NO_USERNAME) })
}

/** [entries] grouped by [labelOf]: the labels in menu order, No label last, Name order inside; no empty group. */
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

/** The filter is offered only when there is more than one kind to choose from. */
fun hasFiles(entries: List<Entry>): Boolean = entries.any { it.retiredAt == 0uL && (it.file != null || it.totp != null || it.item != null) }

/** The pending-saves banner and page title (the same words as the iPhone). */
fun pendingTitle(n: Int): String = trn(n, "{0} saved logins to review")

/** The entry a pending save's "Update" applies to: the first match. */
fun updateTarget(matches: List<String>): String? = matches.firstOrNull()

// ------------------------------------------------------------- long lists
// APP-UI.md "Long lists": Recent, letter sections, one row per site and the
// letter tiles, with sort Name, no search and the pill on the whole vault.

/** Recent shows at most this many. */
const val RECENT_SHOWN = 5
/** Opened entries kept per vault on this device. */
const val RECENT_KEPT = 20
/** How many uses a device's Recent record keeps (`recentEntry`), so each entry's last use outlives Recent's 20. */
const val RECORD_USES_KEPT = 500
/**
 * The activity event a locked use writes into the device's box (site,
 * username): read at an unlock, on this device or another, into Recent,
 * never shown as activity (APP-PROTOCOL "Activity while locked").
 */
const val USED = "used"
/**
 * The activity event for a login filled, while locked, on a site it is not
 * saved for (SPEC.md 6.32): `site` is the login's site, a space, then the
 * site it was filled on; `name` its username. Read at an unlock into the
 * login's alternate sites, never shown.
 */
const val ALT_SITE = "alt_site"

/** [e] with [site] among its alternate sites; null when it is the login's own site, there already, not a site, or [e] is not a login. */
fun addingAltSite(e: Entry, site: String, now: ULong): Entry? {
    if (e.deleted || e.retiredAt != 0uL || e.item != null || e.file != null || (e.password.isEmpty() && e.totp == null)) return null
    val alt = siteKey(siteToHost(site) ?: site) ?: return null
    val was = uniffi.vulti_ffi.cleanAltHosts(e.host, e.altHosts)
    val next = uniffi.vulti_ffi.cleanAltHosts(e.host, was + alt)
    if (next == was) return null
    return e.copy(altHosts = next, updatedAt = maxOf(now, e.updatedAt + 1u))
}

/** The live logins saved for [site] under [username] (a password or a code; never a passkey alone). */
fun loginsFor(entries: List<Entry>, site: String, username: String): List<Entry> {
    val h = siteKey(siteToHost(site) ?: site) ?: return emptyList()
    return entries.filter {
        !it.deleted && it.retiredAt == 0uL && it.item == null && it.file == null && it.username == username &&
            (it.password.isNotEmpty() || it.totp != null) && siteKey(it.host) == h
    }
}

/**
 * The logins a page on [page] can change from the browser extension (Edit, Save 2FA code): those Fill
 * finds there, by the registrable domain, the one saved for this very host first. Password logins only:
 * a passkey or an item often has the same username, and a retired login stays as it is.
 * [username] null: any (EntryList.browserLogins on Apple).
 */
fun browserLogins(entries: List<Entry>, page: String, username: String?): List<Entry> {
    val host = siteToHost(page) ?: page
    val key = siteKey(host) ?: return emptyList()
    return entries.filter {
        !it.deleted && it.retiredAt == 0uL && it.file == null && it.item == null && it.passkey == null &&
            (username == null || it.username == username) && siteKey(it.host) == key
    }.sortedByDescending { siteToHost(it.host) == host }
}

/** What Edit's "Alternate sites" shows, and what it saves from what was typed (commas or spaces between). */
fun altSitesText(e: Entry): String = e.altHosts.joinToString(", ")
fun altSitesTyped(typed: String, host: String): List<String> =
    uniffi.vulti_ffi.cleanAltHosts(host, typed.split(',', ' ', '\n').filter { it.isNotBlank() }.mapNotNull { siteToHost(it) })
/** A reopen of the vault's top Recent entry is written to the vault again only this long (seconds) after its last use. */
const val REUSE_WRITE_AFTER = 3_600uL
/** The letter tiles show from this many rows in the sections. */
const val INDEX_FROM = 40

/** Recent, sections, site rows and the index: sort Name, no search, the pill on the whole vault. */
fun isLongList(sort: Sort, query: String, wholeVault: Boolean): Boolean = sort == Sort.NAME && query.isBlank() && wholeVault

/** The section of a row titled [title]: its first letter, folded (accents, case, width), A-Z; "#" for anything else. */
fun letterOf(title: String): String {
    val folded = java.text.Normalizer.normalize(title.trim(), java.text.Normalizer.Form.NFKD)
        .replace(Regex("\\p{M}+"), "").uppercase(Locale.ROOT)
    val c = folded.firstOrNull() ?: return "#"
    return if (c in 'A'..'Z') c.toString() else "#"
}

/** A login (not a file or an item) with a site: what site rows group. */
fun groupable(e: Entry): Boolean = e.file == null && e.item == null && e.host.isNotEmpty()

private val byUsername = compareBy<Entry>({ Sites.fold(it.username) }, { it.id })

/** A row of the long list: one entry, or the logins of one site (two or more), by username. */
sealed class ListRow {
    abstract val key: String
    data class One(val entry: Entry) : ListRow() { override val key: String get() = entry.id }
    class Site(val host: String, val logins: List<Entry>) : ListRow() {
        override val key: String get() = siteRowKey(host)
        override fun toString() = "Site" // never the site or ids in a log
    }
}

/** A site row's key (and the site page's), apart from entry ids. */
fun siteRowKey(host: String): String = "site:" + rootSiteKey(host)

/** A letter section of the long list. */
class ListSection(val letter: String, val rows: List<ListRow>) {
    override fun toString() = "ListSection($letter, ${rows.size})"
}

/** [byName] (in Name order) as letter sections, "#" first, with the logins of one site (two or more) as one site row. */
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

/** How many rows [sections] hold: the letter tiles show from [INDEX_FROM]. */
fun rowCount(sections: List<ListSection>): Int = sections.sumOf { it.rows.size }

/**
 * A site page: the logins of [host] among [entries], those in Recent ([used]:
 * id to when) first, newest first, then the rest by username. A retired login is not one of them.
 */
fun siteLogins(entries: List<Entry>, host: String, used: Map<String, Long> = emptyMap()): List<Entry> =
    entries.filter { groupable(it) && it.retiredAt == 0uL && rootSiteKey(it.host) == rootSiteKey(host) }
        .sortedWith(compareByDescending<Entry> { used[it.id] ?: -1L }.then(byUsername))

/** A site row's second line. */
fun accountsLine(n: Int): String = trn(n, "{0} accounts")

/** Recent: of [shown], those opened on this device ([used]: id to time), newest first, at most [RECENT_SHOWN]. */
fun recentOf(shown: List<Entry>, used: Map<String, Long>): List<Entry> {
    if (used.isEmpty()) return emptyList()
    return shown.filter { it.id in used }
        .sortedWith(compareByDescending<Entry> { used.getValue(it.id) }.thenBy { it.id })
        .take(RECENT_SHOWN)
}

/** [shown] with [recent] (from [recentOf]) moved to the top, in Recent order: a flat list, a search or a site's logins. */
fun recentFirst(shown: List<Entry>, recent: List<Entry>): List<Entry> {
    if (recent.isEmpty()) return shown
    val ids = recent.mapTo(HashSet()) { it.id }
    return recent + shown.filter { it.id !in ids }
}

/** [used] with [id] opened at [at]: the newest [RECENT_KEPT]. */
fun noting(used: Map<String, Long>, id: String, at: Long): Map<String, Long> = newest(used + (id to at))

/** Both, the later time of an id kept: the newest [RECENT_KEPT]. */
fun mergeRecent(a: Map<String, Long>, b: Map<String, Long>): Map<String, Long> {
    val m = HashMap(a)
    b.forEach { (id, t) -> if ((m[id] ?: -1L) < t) m[id] = t }
    return newest(m)
}

private fun newest(m: Map<String, Long>): Map<String, Long> =
    if (m.size <= RECENT_KEPT) m
    else m.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
        .take(RECENT_KEPT).associate { it.key to it.value }

// ------------------------------------------------------------------ files

private fun extension(name: String): String = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length < name.length - 1 }.orEmpty()

/** The label the Add form starts with: the file's name without its extension. */
fun defaultLabel(fileName: String): String {
    val ext = extension(fileName)
    return if (ext.isEmpty()) fileName else fileName.dropLast(ext.length + 1)
}

/** The file name's extension in capitals, "FILE" if it has none. */
fun fileType(fileName: String): String = extension(fileName).uppercase().ifEmpty { tr("FILE") }

/** "512 B", "340 KB", "1.2 MB" ("1,2 MB" in German): decimal units, halves up; the same on every platform. */
fun fileSize(bytes: Long): String = when {
    bytes < 1000 -> "$bytes B"
    bytes < 999_500 -> "${(bytes + 500) / 1000} KB"
    else -> ((bytes / 50_000 + 1) / 2).let { tenths -> "${tenths / 10}${Words.decimalPoint}${tenths % 10} MB" }
}

/** A file's second line in the list: "PDF · 1.2 MB". */
fun fileLine(f: FileRef): String = "${fileType(f.name)} · ${fileSize(f.size.toLong())}"

/** What Open can show inside the app. */
enum class Preview { IMAGE, TEXT, PDF, NONE }

private val imageTypes = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")
private val textTypes = setOf("txt", "md", "csv", "log", "json", "xml", "yaml", "yml", "ini", "conf", "pem", "asc")

/** Images, text and PDF are shown in the app; anything else is "No preview. Use Export". */
fun previewOf(f: FileRef): Preview {
    val ext = extension(f.name).lowercase()
    val mime = f.mime.lowercase()
    return when {
        ext == "pdf" || mime == "application/pdf" -> Preview.PDF
        ext in imageTypes || (ext.isEmpty() && mime.startsWith("image/")) -> Preview.IMAGE
        ext in textTypes || (ext.isEmpty() && mime.startsWith("text/")) -> Preview.TEXT
        else -> Preview.NONE
    }
}

// ---------------------------------------------------------------- folders
// APP-UI.md "Files": the file explorer. A file's or secure note's folder is
// a path of names joined by "/" ("" for the top); a folder exists while a
// file or note sits in it (or under it), or as an empty one kept on this
// device only.

object FileTree {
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

    /** True for a secure note: notes sit in folders beside the files. */
    fun isNote(e: Entry): Boolean = e.file == null && e.item?.kind == "note"

    /** The folder [e] sits in; null when it is neither a file nor a note. */
    fun folder(e: Entry): String? = e.file?.folder ?: if (isNote(e)) e.item!!.folder else null

    /** A file's label, or a note's title. */
    fun label(e: Entry): String = e.file?.label ?: e.item?.title.orEmpty()

    /** [e] placed in [folder]. */
    fun placed(e: Entry, folder: String): Entry = when {
        e.file != null -> e.copy(file = e.file!!.copy(folder = folder))
        isNote(e) -> e.copy(item = e.item!!.copy(folder = folder))
        else -> e
    }

    /** The folder above [path] ("" for a top folder). */
    fun parent(path: String): String = path.substringBeforeLast('/', "")

    /** The last name of [path]. */
    fun name(path: String): String = path.split('/').lastOrNull { it.isNotEmpty() }.orEmpty()

    /** [name] inside [folder]. */
    fun join(folder: String, name: String): String = folderPath(if (folder.isEmpty()) name else "$folder/$name")

    /** The live files and notes. */
    fun files(entries: List<Entry>): List<Entry> = entries.filter { folder(it) != null && !it.deleted }

    /** Every folder: those the files and notes sit in, their parents, and [extra]. */
    fun folders(entries: List<Entry>, extra: Set<String> = emptySet()): Set<String> {
        val all = HashSet<String>()
        for (start in files(entries).map { folder(it)!! } + extra) {
            var p = start
            while (p.isNotEmpty() && all.add(p)) p = parent(p)
        }
        return all
    }

    /** The folders right inside [folder], by name. */
    fun subfolders(folder: String, folders: Set<String>): List<String> =
        folders.filter { it.isNotEmpty() && parent(it) == folder }.sortedWith(compareBy(byName, ::name))

    /** The files and notes right inside [folder], by label. */
    fun filesIn(folder: String, entries: List<Entry>): List<Entry> =
        files(entries).filter { folder(it) == folder }.sortedWith(byLabel)

    /** True when [path] is [folder] or inside it. */
    fun within(path: String, folder: String): Boolean = folder.isEmpty() || path == folder || path.startsWith("$folder/")

    /** How many files are in [folder], at any depth. */
    fun count(folder: String, entries: List<Entry>): Int = files(entries).count { within(folder(it)!!, folder) }

    /** [path] with the folder [from] (and what is in it) renamed to [to]. */
    fun moved(path: String, from: String, to: String): String =
        if (from.isEmpty() || !within(path, from)) path else folderPath(to + path.substring(from.length))

    /**
     * The files to save so that folder [from] becomes [to]: rename it, or,
     * with [to] its parent, delete it and move what it held up one level.
     */
    fun movedFiles(entries: List<Entry>, from: String, to: String): List<Entry> = files(entries).mapNotNull { e ->
        val old = folder(e)!!
        val new = moved(old, from, to)
        if (new == old) null else placed(e, new)
    }

    /** Files whose label, name or folder matches [query], and notes whose title, text or folder does, by label. */
    fun search(entries: List<Entry>, query: String): List<Entry> {
        val q = Sites.fold(Sites.trim(query))
        return files(entries).filter {
            q.isEmpty() || Sites.fold(label(it)).contains(q) || Sites.fold(it.file?.name ?: it.notes).contains(q) ||
                Sites.fold(folder(it)!!).contains(q)
        }.sortedWith(byLabel)
    }

    /**
     * New folder (or a rename) [name] inside [parent]: its path, or null for a
     * name that is empty or already a folder among [folders] ([same]: the
     * folder being renamed, which may keep its name). A "/" becomes "-".
     */
    fun named(parent: String, name: String, folders: Set<String>, same: String? = null): String? {
        val path = join(parent, name.replace('/', '-'))
        if (path.isEmpty() || parent(path) != parent) return null
        return if (path == same || path !in folders) path else null
    }

    /** The folders a file may move to: the top, then every folder by path. */
    fun moveTargets(folders: Set<String>): List<String> = listOf("") + folders.sortedWith(byName)

    /** Delete's title. */
    fun deleteTitle(path: String): String = tr("Delete folder “{0}”?", name(path))

    /** Delete's message: what happens to what the folder holds; nothing is deleted. */
    fun deleteMessage(path: String, entries: List<Entry>): String {
        val n = count(path, entries)
        if (n == 0) return tr("It is empty.")
        val up = parent(path).let { if (it.isEmpty()) tr("Files") else name(it) }
        return trn(n, "Its {0} items move to {1}. Nothing is deleted.", up)
    }

    /** A folder row's second line. */
    fun countLine(n: Int): String = trn(n, "{0} items")
}

/**
 * The detail's "Last used" (APP-UI.md "Entry detail"), [t] and [now] in unix
 * seconds: "today 14:05", "yesterday 09:30", or the day and time.
 */
fun lastUsedText(t: Long, now: Long = System.currentTimeMillis() / 1000, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
    val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).apply { timeZone = zone }.format(java.util.Date(t * 1000))
    fun day(s: Long) = java.util.Calendar.getInstance(zone).apply { timeInMillis = s * 1000 }.let { it.get(java.util.Calendar.YEAR) * 1000 + it.get(java.util.Calendar.DAY_OF_YEAR) }
    val today = day(now)
    return when (day(t)) {
        today -> tr("today {0}", time)
        day(now - 86_400) -> tr("yesterday {0}", time)
        else -> java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT)
            .apply { timeZone = zone }.format(java.util.Date(t * 1000))
    }
}

/**
 * Passkeys shown with their login (the core's `passkeyFolds`, SPEC.md 6.13): the
 * vault keeps a passkey as its own entry; the lists show the login once, marked,
 * and its page says "Passkey stored". [listed]: the entries the lists show, all
 * but the passkey entries shown with a login. [of]: a login's id to its passkey entries.
 */
class PasskeyFolds private constructor(val listed: List<Entry>, val of: Map<String, List<Entry>>) {
    companion object {
        val NONE = PasskeyFolds(emptyList(), emptyMap())
        /** Nothing put together: every entry is listed. */
        fun plain(entries: List<Entry>) = PasskeyFolds(entries, emptyMap())
        fun of(entries: List<Entry>): PasskeyFolds {
            // Most vaults hold no passkey: nothing to ask the core then.
            if (entries.none { it.passkey != null && !it.deleted }) return plain(entries)
            val folds = uniffi.vulti_ffi.passkeyFolds(entries)
            if (folds.isEmpty()) return plain(entries)
            val byId = entries.associateBy { it.id }
            val hidden = folds.map { it.passkey }.toSet()
            val of = folds.groupBy({ it.login }, { byId[it.passkey] }).mapValues { it.value.filterNotNull() }
            return PasskeyFolds(entries.filter { it.id !in hidden }, of)
        }
    }
}
