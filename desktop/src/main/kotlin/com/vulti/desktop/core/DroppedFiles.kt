// What a drop on the window hands the app, as files to keep (docs/APP-UI.md
// "Files from other apps"): files as they are, and a folder as the files in
// it, each with the folder path it sits at under the dropped folder's name.
package com.vulti.desktop.core

import java.nio.file.Files
import java.nio.file.Path

object DroppedFiles {
    /** At most this many files from one drop; the rest are left out. */
    const val LIMIT = 200

    /** [folder]: "" for a file dropped on its own, "Taxes/2025" for one in the dropped folder Taxes' subfolder 2025. */
    data class Item(val path: Path, val folder: String)

    /**
     * The files of [paths], folders opened (hidden files and folders left
     * out), in path order within each folder. Returns the items and how
     * many files past [limit] were left out.
     */
    fun expand(paths: List<Path>, limit: Int = LIMIT): Pair<List<Item>, Int> {
        val items = ArrayList<Item>()
        var skipped = 0
        fun add(i: Item) { if (items.size < limit) items += i else skipped++ }
        for (p in paths) {
            if (Files.isRegularFile(p)) { add(Item(p, "")); continue }
            if (!Files.isDirectory(p)) continue
            val top = p.fileName?.toString() ?: continue
            val found = try {
                Files.walk(p).use { s ->
                    s.filter { f -> Files.isRegularFile(f) && p.relativize(f).none { hidden(it.toString()) } }
                        .sorted(compareBy<Path> { p.relativize(it).toString().lowercase() })
                        .toList()
                }
            } catch (e: Exception) { emptyList() }
            for (f in found) {
                val under = p.relativize(f).parent?.joinToString("/") ?: ""
                add(Item(f, join(top, under)))
            }
        }
        return items to skipped
    }

    private fun hidden(name: String) = name.startsWith(".") || name.equals("desktop.ini", true) || name.equals("Thumbs.db", true)

    /** [folder] under [parent] ("" for the top). */
    fun join(parent: String, folder: String): String = listOf(parent, folder).filter { it.isNotEmpty() }.joinToString("/")
}
