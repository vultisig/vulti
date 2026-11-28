// The vault list's search, sort and filter (APP-UI.md: Name (default),
// Newest, Recently changed; Passwords, Files, 2FA, All) and the words a file is shown
// with. Plain Kotlin so it is tested on the JVM.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.FileRef
import java.util.Locale

enum class Sort(val label: String) {
    NAME("Name"),
    NEWEST("Newest"),
    RECENT("Recently changed"),
}

/** The filter beside the sort menu, shown when the vault holds a file or a one-time code. */
enum class Kind(val label: String) {
    PASSWORDS("Passwords"),
    FILES("Files"),
    CODES("2FA"),
    ALL("All");

    /** A login with a password (a code alone is 2FA only), a file, or anything with a one-time code. */
    fun matches(e: Entry): Boolean = when (this) {
        ALL -> true
        PASSWORDS -> e.file == null && !(e.password.isEmpty() && e.username.isEmpty() && e.totp != null)
        FILES -> e.file != null
        CODES -> e.totp != null
    }
}

/** What Name order goes by: a file's label, a login's site. */
private fun nameOf(e: Entry): String = (e.file?.label ?: e.host).lowercase()

private val byName = compareBy<Entry>({ nameOf(it) }, { it.username.lowercase() }, { it.id })

/**
 * Entries of [kind] matching [query], in [sort] order. A login matches on its
 * site or username, a file on its label or file name; case-insensitive.
 * [only]: the "decoy" segment of the filter pill, the ids that are in the
 * decoy; null shows everything. Search, sort and kind apply within either.
 */
fun visibleEntries(entries: List<Entry>, query: String, sort: Sort, kind: Kind = Kind.ALL, only: Set<String>? = null): List<Entry> {
    val q = query.trim().lowercase()
    val shown = if (only == null) entries else entries.filter { it.id in only }
    val ofKind = shown.filter(kind::matches)
    val matching = if (q.isEmpty()) ofKind else ofKind.filter { e ->
        val f = e.file
        if (f != null) f.label.lowercase().contains(q) || f.name.lowercase().contains(q)
        else e.host.lowercase().contains(q) || e.username.lowercase().contains(q)
    }
    return when (sort) {
        Sort.NAME -> matching.sortedWith(byName)
        Sort.NEWEST -> matching.sortedWith(compareByDescending<Entry> { it.createdAt }.then(byName))
        Sort.RECENT -> matching.sortedWith(compareByDescending<Entry> { it.updatedAt }.then(byName))
    }
}

/** The filter is offered only when there is more than one kind to choose from. */
fun hasFiles(entries: List<Entry>): Boolean = entries.any { it.file != null || it.totp != null }

/** Banner text for pending saves, or null when there are none. */
fun pendingBanner(count: Int): String? = if (count == 0) null else "$count saved logins to review"

/** The entry a pending save's "Update" applies to: the first match. */
fun updateTarget(matches: List<String>): String? = matches.firstOrNull()

// ------------------------------------------------------------------ files

private fun extension(name: String): String = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() && it.length < name.length - 1 }.orEmpty()

/** The label the Add form starts with: the file's name without its extension. */
fun defaultLabel(fileName: String): String {
    val ext = extension(fileName)
    return if (ext.isEmpty()) fileName else fileName.dropLast(ext.length + 1)
}

/** The file name's extension in capitals, "FILE" if it has none. */
fun fileType(fileName: String): String = extension(fileName).uppercase().ifEmpty { "FILE" }

/** "512 B", "340 KB", "1.2 MB": decimal units, as the system (and the Apple apps) show file sizes. */
fun fileSize(bytes: Long): String = when {
    bytes < 1000 -> "$bytes B"
    bytes < 999_500 -> "${(bytes + 500) / 1000} KB"
    else -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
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
