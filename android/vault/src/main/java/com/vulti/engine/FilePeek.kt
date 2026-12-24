// APP-UI.md "Files": a file's detail shows a preview of it, and a tap opens
// it. Images and a PDF's first page are drawn by each app; a text file's
// preview is its first lines, cut here so every app cuts it the same way.
package com.vulti.engine

/** Most bytes of a text file read for its preview. */
const val PEEK_TEXT_BYTES = 4096
/** Most lines of a text file shown in its preview. */
const val PEEK_TEXT_LINES = 12

/** A text file's first lines, for its detail's preview; null when it has nothing to show. */
fun peekText(bytes: ByteArray): String? {
    val head = String(bytes, 0, minOf(bytes.size, PEEK_TEXT_BYTES), Charsets.UTF_8)
    val lines = head.lines()
    val shown = lines.take(PEEK_TEXT_LINES).joinToString("\n").trimEnd()
    if (shown.isBlank()) return null
    return if (lines.size > PEEK_TEXT_LINES || bytes.size > PEEK_TEXT_BYTES) "$shown\n…" else shown
}
