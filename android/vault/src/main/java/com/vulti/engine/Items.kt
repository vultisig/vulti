// Typed items (APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"): new and
// edited item entries, built from the core's kinds (`itemKinds()`) so every
// screen, the desktop JVM test and the Apple apps agree. Plain Kotlin.
package com.vulti.engine

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.Item
import uniffi.vulti_ffi.ItemDraft
import uniffi.vulti_ffi.cardLastFour
import uniffi.vulti_ffi.folderPath
import uniffi.vulti_ffi.ItemKind
import uniffi.vulti_ffi.itemDraft
import uniffi.vulti_ffi.itemKinds
import uniffi.vulti_ffi.itemName
import uniffi.vulti_ffi.itemTitle

object Items {
    /** The item field listing a card's or ID's photo entries (core `item::PHOTOS`); not one of the kind's fields. */
    const val PHOTOS = "photos"
    /** The folder a scan's photos are saved in: vault data, the same on every device, so never translated. */
    const val SCANS = "Scans"
    /** The most photos a card or ID keeps. */
    const val MAX_PHOTOS = 4

    /** Kinds whose form has Scan and keeps photos. */
    fun scans(kind: String): Boolean = kind == "card" || kind == "identity"

    /** Every kind, in "+" menu order. */
    val kinds: List<ItemKind> by lazy { itemKinds() }

    fun kind(name: String): ItemKind? = kinds.firstOrNull { it.kind == name }

    /** The last four digits of a card's [number], to tell it by; none of a number under eight digits, where four would be most of it. */
    fun lastFour(number: String): String = if (RustCore.items) cardLastFour(number) else ItemsBefore.lastFour(number)

    /** "Card ending 4242", or "Card". */
    fun cardLine(number: String): String = lastFour(number).let { if (it.isEmpty()) tr("Card") else tr("Card ending {0}", it) }

    /** What a row and the detail are called. */
    fun title(item: Item): String {
        if (!RustCore.items) return ItemsBefore.title(item)
        val name = itemName(item)
        return if (name.word) say(name.text) else name.text
    }

    private fun draft(kind: String, title: String, folder: String, keys: List<String>): ItemDraft =
        if (RustCore.items) itemDraft(kind, title, folder, keys) else ItemsBefore.draft(kind, title, folder, keys)

    /**
     * A new item entry: no site, username or password, not quick, added at [now].
     * [folder] places a note on the Files side ("" for the top).
     */
    fun newEntry(kind: String, title: String, fields: Map<String, String>, notes: String, now: ULong, folder: String = ""): Entry {
        val d = draft(kind, title, folder, emptyList())
        return Entry(newEntryId(), "", "", "", notes, false, now, now, false,
            item = Item(kind, d.title, fields.filterValues { it.isNotEmpty() }, d.folder))
    }

    /**
     * An edit keeps id, createdAt, the kind and any field this version does not
     * know; the kind's own fields are replaced by [fields].
     */
    fun edited(old: Entry, title: String, fields: Map<String, String>, notes: String, now: ULong): Entry {
        val item = old.item ?: return old
        val keys = item.fields.keys.toList()
        val d = draft(item.kind, title, "", keys)
        val all = d.kept.map { keys[it.toInt()] }.associateWith { item.fields.getValue(it) } + fields
        return old.copy(host = "", username = "", password = "", quick = false, notes = notes,
            item = item.copy(title = d.title, fields = all.filterValues { it.isNotEmpty() }),
            updatedAt = maxOf(now, old.updatedAt + 1u), deleted = false)
    }

    /**
     * Save is allowed once there is a title, a field or (a note) text. Asked at every key press, so not of the
     * core: a call costs more than the answer, and would send it every field each time.
     */
    fun canSave(title: String, fields: Map<String, String>, notes: String): Boolean =
        title.isNotBlank() || fields.values.any { it.isNotBlank() } || notes.isNotBlank()

    /** The row's second line: the kind's name ("Card"), or "Item" for a kind this version does not know. */
    fun subtitle(item: Item): String = kind(item.kind)?.name?.let(::say) ?: tr("Item")
}

/** The rules as they were written here, for [RustCore.items] off. */
object ItemsBefore {
    fun lastFour(number: String): String = number.filter { it.isDigit() }.let { if (it.length < 8) "" else it.takeLast(4) }

    fun title(item: Item): String {
        val t = itemTitle(item)
        if (item.title.isNotBlank()) return t
        // Named after its kind or a secret key's type: the core's words. Anything else is the user's.
        val k = Items.kind(item.kind)
        return if (k == null || t == k.name || t in k.types) say(t) else t
    }

    fun draft(kind: String, title: String, folder: String, keys: List<String>): ItemDraft {
        val known = Items.kind(kind)?.fields?.map { it.key }?.toSet() ?: emptySet()
        return ItemDraft(title.trim(), if (kind == "note") folderPath(folder) else "",
            keys.indices.filter { keys[it] !in known }.map { it.toUInt() })
    }
}
