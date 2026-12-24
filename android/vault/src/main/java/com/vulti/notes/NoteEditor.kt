// Notes (docs/APP-UI.md "Notes"): a secure note is Markdown, written in a
// page like Apple's Notes. One editor for Android and the desktop app: it
// hides the marks and shows what they mean (headings large, **bold** bold,
// a checklist a round box to tick, a bullet a dot, a link its words in
// gold, a picture the picture), takes typed Markdown too, and saves the
// Markdown word for word, as the iPhone and Mac do
// (apple/Shared/UI/NoteEditor.swift).
package com.vulti.notes

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.min
import kotlin.math.roundToInt
import com.vulti.engine.tr

/** The Markdown a note understands. */
object NoteMarkdown {
    /** A line's own mark: 1 indent, 2 heading #s, 3-4 checklist (bullet, state), 5 bullet, 6-7 number and its . or ), 8 quote >s. */
    val lineMark = Regex("""^([ \t]*)(?:(#{1,6})[ \t]+|([-*+])[ \t]+\[([ xX])\](?:[ \t]+|$)|([-*+])[ \t]+|(\d{1,9})([.)])[ \t]+|(>+)[ \t]?)""")
    /** A picture: `![](vulti:<file entry id>)` on a line of its own. */
    val picture = Regex("""^!\[[^\]\n]*\]\(vulti:([A-Za-z0-9_-]{1,64})\)[ \t]*$""")
    private val rule = Regex("""^[ \t]*([-*_])(?:[ \t]*\1){2,}[ \t]*$""")
    private val tableRow = Regex("""^[ \t]*\|.*\|[ \t]*$""")
    private val tableMarks = Regex("""[|:]|(?<=\|)[ \t]*-{3,}[ \t]*(?=\|)""")
    private val code = Regex("""`([^`\n]+)`""")
    private val image = Regex("""!\[([^\]\n]*)\]\(([^)\s]+)\)""")
    private val link = Regex("""(?<!!)\[([^\]\n]+)\]\(([^)\s]+)\)""")
    private val bold = Regex("""(\*\*|__)(?=\S)(.+?)(?<=\S)\1""")
    private val italic = Regex("""(?<![*\w])\*(?=[^\s*])(.+?)(?<=[^\s*])\*(?!\*)|(?<![_\w])_(?=[^\s_])(.+?)(?<=[^\s_])_(?!\w)""")
    private val strike = Regex("""~~(?=\S)(.+?)(?<=\S)~~""")
    private val bareUrl = Regex("""\b(?:https?://|mailto:)[^\s<>()\[\]]+[^\s<>()\[\].,;:!?'"]""")

    const val CHECK = "check"
    const val LINK = "link"
    const val PICTURE = "picture"
    /** Where a note's pictures are kept among the files. */
    const val PICTURE_FOLDER = "Note pictures"

    /** Only web and mail links open; anything else in a note is just text. */
    fun openable(s: String): String? {
        val scheme = s.substringBefore(':', "").lowercase()
        return if (scheme in setOf("http", "https", "mailto") && s.length > scheme.length + 1) s else null
    }

    /** The colours a note is drawn in. */
    data class Ink(val text: Color, val muted: Color, val gold: Color, val codeBack: Color) {
        val faint get() = muted.copy(alpha = 0.45f)
        companion object { val plain = Ink(Color.Black, Color.Gray, Color.Black, Color.LightGray) }
    }

    /**
     * A run of the note's characters the page does not show, with [with]
     * shown in its place. A cursor that would stand inside it goes to its
     * end when [after] (a line's own mark, an opening mark), else to its
     * start (a closing mark). [line]: a line's own mark (a list's, a
     * heading's), which the cursor never stands before.
     */
    class Hidden(val start: Int, val end: Int, val with: AnnotatedString = AnnotatedString(""),
                 val after: Boolean = true, val line: Boolean = false)

    /** The note styled, on its own characters, and the marks the page hides. */
    class Look(val styled: AnnotatedString, val hidden: List<Hidden>) {
        /** What the page shows: the styled note without its hidden marks, and where each character went. */
        fun shown(): TransformedText {
            val n = styled.length
            val o2t = IntArray(n + 1)
            val t2o = ArrayList<Int>(n + 1)
            val b = AnnotatedString.Builder(n)
            var pos = 0
            // A closing mark: the cursor just after the words before it stays before the mark.
            var before: Int? = null
            fun visible(until: Int) {
                for (o in pos until until) {
                    o2t[o] = b.length
                    t2o.add(before ?: o)
                    before = null
                }
                if (until > pos) b.append(styled.subSequence(pos, until))
                pos = until
            }
            for (h in hidden.sortedBy { it.start }) {
                if (h.start < pos || h.end > n || h.end <= h.start) continue
                visible(h.start)
                val t = b.length
                val r = h.with.length
                b.append(h.with)
                // On the placeholder: the mark's start; the cursor rules (NoteEdits.caret) step on from there.
                for (i in 0 until r) t2o.add(h.start)
                if (r > 0) before = null
                for (o in h.start until h.end) o2t[o] = if (o == h.start) t else if (h.after) t + r else t
                if (r == 0 && !h.after) before = before ?: h.start
                pos = h.end
            }
            visible(n)
            o2t[n] = b.length
            t2o.add(before ?: n)
            val shownLength = b.length
            return TransformedText(b.toAnnotatedString(), object : OffsetMapping {
                override fun originalToTransformed(offset: Int) = o2t[offset.coerceIn(0, n)]
                override fun transformedToOriginal(offset: Int) = t2o[offset.coerceIn(0, shownLength)]
            })
        }
    }

    /** What is drawn on a placeholder (tag [DRAWN]): a list's dot, a checklist's round box, a quote's bar, a rule. */
    const val DRAWN = "drawn"
    /** An em space: the room a drawn mark stands in. */
    private const val ROOM = "\u2003"

    /**
     * The note's look: the same characters, styled, and the marks the page
     * hides. [pictureHeight] is a picture's height on the page in sp, or
     * null while it is not here.
     */
    fun look(text: String, ink: Ink, size: TextUnit, pictureHeight: (String) -> Float?): Look {
        val hidden = mutableListOf<Hidden>()
        fun placeholder(levels: Int, drawn: String, extra: (AnnotatedString.Builder.(Int, Int) -> Unit)? = null): AnnotatedString =
            buildAnnotatedString {
                append("$ROOM\u2002".repeat(levels))
                val a = length
                append("$ROOM\u2002")
                addStringAnnotation(DRAWN, drawn, a, a + 1)
                extra?.invoke(this, a, a + 2)
            }
        val styled = buildAnnotatedString {
            append(text)
            addStyle(SpanStyle(color = ink.text), 0, text.length)
            val mono = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = size * 0.9f)
            var fence = false
            var start = 0
            while (start <= text.length) {
                val nl = text.indexOf('\n', start).let { if (it < 0) text.length else it }
                val line = text.substring(start, nl)
                fun at(r: IntRange) = (start + r.first) to (start + r.last + 1)
                fun span(s: SpanStyle, r: IntRange) { val (a, b) = at(r); if (b > a) addStyle(s, a, b) }
                run line@{
                    if (line.trim().startsWith("```")) {
                        addStyle(mono.copy(color = ink.faint), start, nl); fence = !fence; return@line
                    }
                    if (fence) { addStyle(mono.copy(background = ink.codeBack), start, nl); return@line }
                    if (line.isEmpty()) return@line
                    if (rule.matches(line)) {
                        hidden += Hidden(start, nl, buildAnnotatedString { append(" "); addStringAnnotation(DRAWN, "rule", 0, 1) }, line = true)
                        return@line
                    }
                    picture.find(line)?.let { m ->
                        val id = m.groupValues[1]
                        val h = pictureHeight(id)
                        if (h == null) {
                            // Not here (yet): the mark shows, small and faint.
                            addStyle(SpanStyle(fontSize = size * 0.7f, color = ink.faint), start, nl)
                            return@line
                        }
                        // The picture's line is as tall as the picture: one unseen space set that tall. The picture is drawn on it.
                        hidden += Hidden(start, nl, buildAnnotatedString {
                            append(" ")
                            addStyle(SpanStyle(fontSize = ((h + 12f) / 1.17f).sp, color = Color.Transparent), 0, 1)
                            addStringAnnotation(PICTURE, id, 0, 1)
                        }, line = true)
                        return@line
                    }
                    if (tableRow.matches(line)) {
                        addStyle(mono, start, nl)
                        tableMarks.findAll(line).forEach { span(SpanStyle(color = ink.faint), it.range) }
                        inline(this, hidden, line, start, ink, size)
                        return@line
                    }
                    val m = lineMark.find(line)
                    var rest = 0
                    if (m != null) {
                        rest = m.range.last + 1
                        val g = m.groups
                        val indent = g[1]!!.value
                        val levels = (indent.count { it == '\t' } * 2 + indent.count { it == ' ' }) / 2
                        val (a, b) = at(m.range)
                        when {
                            g[2] != null -> {
                                val level = g[2]!!.value.length
                                val scale = listOf(1.6f, 1.35f, 1.15f, 1.05f, 1f, 1f)[level - 1]
                                addStyle(SpanStyle(fontSize = size * scale,
                                    fontWeight = if (level <= 2) FontWeight.Bold else FontWeight.SemiBold), start, nl)
                                hidden += Hidden(a, b, line = true)
                            }
                            g[3] != null -> {
                                val ticked = g[4]!!.value != " "
                                val box = "${start + g[4]!!.range.first - 1}"
                                hidden += Hidden(a, b, placeholder(levels, if (ticked) "checked" else "check") { x, y ->
                                    addStringAnnotation(CHECK, box, x, y)
                                }, line = true)
                                if (ticked && nl > start + rest) {
                                    addStyle(SpanStyle(color = ink.muted, textDecoration = TextDecoration.LineThrough), start + rest, nl)
                                }
                            }
                            g[5] != null -> hidden += Hidden(a, b, placeholder(levels, "bullet"), line = true)
                            g[6] != null -> span(SpanStyle(color = ink.gold), g[6]!!.range.first..g[7]!!.range.last)
                            g[8] != null -> {
                                hidden += Hidden(a, b, placeholder(levels, "quote"), line = true)
                                if (nl > start + rest) addStyle(SpanStyle(color = ink.muted), start + rest, nl)
                            }
                        }
                    }
                    inline(this, hidden, line.substring(rest), start + rest, ink, size)
                }
                start = nl + 1
            }
        }
        return Look(styled, hidden)
    }

    /** The marks the page hides, for the edits that step around them. */
    fun hidden(text: String): List<Hidden> = look(text, Ink.plain, 16.sp) { null }.hidden

    /** Bold, italic, struck, code and links within a line: styled, their marks hidden. */
    private fun inline(b: AnnotatedString.Builder, hidden: MutableList<Hidden>, s: String, at: Int, ink: Ink, size: TextUnit) {
        if (s.isEmpty()) return
        val taken = mutableListOf<IntRange>()
        fun free(r: IntRange) = taken.none { it.first <= r.last && r.first <= it.last }
        fun faint(a: Int, n: Int) = b.addStyle(SpanStyle(color = ink.faint), at + a, at + a + n)
        fun hide(a: Int, n: Int, after: Boolean) { hidden += Hidden(at + a, at + a + n, after = after) }
        code.findAll(s).forEach { m ->
            b.addStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = size * 0.9f), at + m.range.first, at + m.range.last + 1)
            b.addStyle(SpanStyle(background = ink.codeBack), at + m.range.first + 1, at + m.range.last)
            hide(m.range.first, 1, true); hide(m.range.last, 1, false)
            taken += m.range
        }
        image.findAll(s).filter { free(it.range) }.forEach { m -> faint(m.range.first, m.range.last - m.range.first + 1); taken += m.range }
        link.findAll(s).filter { free(it.range) }.forEach { m ->
            val label = m.groups[1]!!.range
            hide(m.range.first, 1, true)
            hide(label.last + 1, m.range.last - label.last, false)
            openable(m.groupValues[2])?.let { url ->
                b.addStyle(SpanStyle(color = ink.gold, textDecoration = TextDecoration.Underline), at + label.first, at + label.last + 1)
                b.addStringAnnotation(LINK, url, at + label.first, at + label.last + 1)
            }
            taken += m.range
        }
        bareUrl.findAll(s).filter { free(it.range) }.forEach { m ->
            openable(m.value)?.let { url ->
                b.addStyle(SpanStyle(color = ink.gold, textDecoration = TextDecoration.Underline), at + m.range.first, at + m.range.last + 1)
                b.addStringAnnotation(LINK, url, at + m.range.first, at + m.range.last + 1)
            }
            taken += m.range
        }
        bold.findAll(s).filter { free(it.range) }.forEach { m ->
            b.addStyle(SpanStyle(fontWeight = FontWeight.Bold), at + m.range.first, at + m.range.last + 1)
            hide(m.range.first, 2, true); hide(m.range.last - 1, 2, false)
        }
        italic.findAll(s).filter { free(it.range) }.forEach { m ->
            b.addStyle(SpanStyle(fontStyle = FontStyle.Italic), at + m.range.first, at + m.range.last + 1)
            hide(m.range.first, 1, true); hide(m.range.last, 1, false)
        }
        strike.findAll(s).filter { free(it.range) }.forEach { m ->
            b.addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), at + m.range.first, at + m.range.last + 1)
            hide(m.range.first, 2, true); hide(m.range.last - 1, 2, false)
        }
    }

    /** A note's title: its first line with words in it, without the marks. */
    fun title(text: String): String {
        for (raw in text.split('\n')) {
            if (raw.isBlank() || raw.trim().startsWith("```") || rule.matches(raw)) continue
            var t = lineMark.find(raw)?.let { raw.substring(it.range.last + 1) } ?: raw
            t = image.replace(t, "")
            t = link.replace(t) { it.groupValues[1] }
            for (mark in listOf("**", "__", "~~", "`")) t = t.replace(mark, "")
            t = t.replace("|", " ").split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            if (t.all { it in "-:*_ " }) continue
            return t.take(100)
        }
        return ""
    }

    /** An older note kept its title apart from its text: shown as the first line. */
    fun opening(title: String, notes: String): String {
        val t = title.trim()
        if (t.isEmpty() || title(notes) == t) return notes
        return if (notes.isEmpty()) "# $t\n" else "# $t\n\n$notes"
    }

    /** The file entries a note's pictures are in, in order. */
    fun pictureIds(text: String): List<String> = text.split('\n').mapNotNull { picture.find(it)?.groupValues?.get(1) }
}

/** The formatting bar's and the keyboard's edits: each takes the note and gives the note after it. */
object NoteEdits {
    enum class Line { HEADING, BULLET, NUMBER, CHECK, QUOTE }

    private fun TextFieldValue.put(start: Int, end: Int, s: String, select: TextRange): TextFieldValue =
        copy(text = text.substring(0, start) + s + text.substring(end), selection = select, composition = null)

    /** Bold, italic, struck or code: around the selection, or off again; with nothing selected, the marks with the cursor between. */
    fun wrap(v: TextFieldValue, mark: String): TextFieldValue {
        val a = v.selection.min
        val b = v.selection.max
        val n = mark.length
        if (a == b) return v.put(a, b, mark + mark, TextRange(a + n))
        val t = v.text
        if (a >= n && b + n <= t.length && t.substring(a - n, a) == mark && t.substring(b, b + n) == mark) {
            return v.put(a - n, b + n, t.substring(a, b), TextRange(a - n, b - n))
        }
        val inner = t.substring(a, b)
        if (inner.length >= 2 * n && inner.startsWith(mark) && inner.endsWith(mark)) {
            val bare = inner.substring(n, inner.length - n)
            return v.put(a, b, bare, TextRange(a, a + bare.length))
        }
        return v.put(a, b, mark + inner + mark, TextRange(a + n, b + n))
    }

    private data class Parsed(val indent: String, val kind: Line?, val level: Int, val body: String)

    private fun parse(line: String): Parsed {
        val m = NoteMarkdown.lineMark.find(line)
            ?: return line.takeWhile { it == ' ' || it == '\t' }.let { Parsed(it, null, 0, line.substring(it.length)) }
        val g = m.groups
        val body = line.substring(m.range.last + 1)
        val indent = g[1]!!.value
        return when {
            g[2] != null -> Parsed(indent, Line.HEADING, g[2]!!.value.length, body)
            g[3] != null -> Parsed(indent, Line.CHECK, 0, body)
            g[5] != null -> Parsed(indent, Line.BULLET, 0, body)
            g[6] != null -> Parsed(indent, Line.NUMBER, 0, body)
            else -> Parsed(indent, Line.QUOTE, 0, body)
        }
    }

    /** A list, checklist, quote or heading on every selected line, or off where they all have it. Heading steps # → ## → ### → none. */
    fun line(v: TextFieldValue, kind: Line): TextFieldValue {
        val t = v.text
        val start = t.lastIndexOf('\n', (v.selection.min - 1).coerceAtLeast(-1)).let { if (v.selection.min == 0) 0 else it + 1 }
        val end = t.indexOf('\n', v.selection.max).let { if (it < 0) t.length else it }
        val lines = t.substring(start, end).split('\n')
        val parsed = lines.map(::parse)
        val all = parsed.all { it.kind == kind }
        val level = if (kind == Line.HEADING && parsed.first().kind == Line.HEADING) parsed.first().level + 1 else 1
        var number = 1
        val out = parsed.map { p ->
            if (p.body.isEmpty() && lines.size > 1 && p.kind == null) return@map p.indent
            val mark = when (kind) {
                Line.HEADING -> if (level > 3) "" else "#".repeat(level) + " "
                Line.BULLET -> if (all) "" else "- "
                Line.CHECK -> if (all) "" else "- [ ] "
                Line.QUOTE -> if (all) "" else "> "
                Line.NUMBER -> if (all) "" else "${number++}. "
            }
            p.indent + mark + p.body
        }
        val joined = out.joinToString("\n")
        val firstDelta = out.first().length - lines.first().length
        val total = joined.length - (end - start)
        val a = maxOf(start, v.selection.min + firstDelta)
        val b = maxOf(a, v.selection.max + total)
        return v.put(start, end, joined, TextRange(a, b))
    }

    /**
     * Return in a list carries it on (the next number, an empty box);
     * Return on an empty item ends the list. Given the note before the
     * Return; null for an ordinary Return.
     */
    fun listReturn(v: TextFieldValue): TextFieldValue? {
        if (!v.selection.collapsed) return null
        val at = v.selection.start
        val t = v.text
        val start = if (at == 0) 0 else t.lastIndexOf('\n', at - 1) + 1
        val end = t.indexOf('\n', at).let { if (it < 0) t.length else it }
        val line = t.substring(start, end)
        val m = NoteMarkdown.lineMark.find(line) ?: return null
        if (m.groups[2] != null || at - start < m.range.last + 1) return null
        if (line.substring(m.range.last + 1).isBlank()) return v.put(start, end, "", TextRange(start))
        val g = m.groups
        val indent = g[1]!!.value
        val next = when {
            g[3] != null -> indent + g[3]!!.value + " [ ] "
            g[6] != null -> indent + ((g[6]!!.value.toLongOrNull() ?: 0L) + 1) + g[7]!!.value + " "
            else -> m.value
        }
        val insert = "\n" + next
        return v.put(at, at, insert, TextRange(at + insert.length))
    }

    /** A tap on a checklist's box ticks it, or clears it. [box] is where its `[` is. */
    fun toggleCheck(v: TextFieldValue, box: Int): TextFieldValue {
        if (box + 1 >= v.text.length) return v
        val ticked = v.text[box + 1] != ' '
        return v.put(box + 1, box + 2, if (ticked) " " else "x", v.selection)
    }

    /** Link: the selection becomes its text, and the address is selected to type over. */
    fun link(v: TextFieldValue): TextFieldValue {
        val a = v.selection.min
        val b = v.selection.max
        val chosen = v.text.substring(a, b)
        NoteMarkdown.openable(chosen)?.let { return v.put(a, b, "[]($it)", TextRange(a + 1)) }
        val text = chosen.ifEmpty { "link" }
        return v.put(a, b, "[$text](https://)", TextRange(a + text.length + 3, a + text.length + 11))
    }

    /** A table of two columns, on lines of its own. */
    fun table(v: TextFieldValue): TextFieldValue {
        val a = v.selection.min
        val lead = if (a == 0 || v.text[a - 1] == '\n') "" else "\n"
        val t = lead + "| Column | Column |\n| --- | --- |\n|  |  |\n"
        return v.put(a, v.selection.max, t, TextRange(a + lead.length + 2, a + lead.length + 8))
    }

    /** Code: `inline` on one line, a fenced block over several. */
    fun code(v: TextFieldValue): TextFieldValue {
        val a = v.selection.min
        val b = v.selection.max
        val chosen = v.text.substring(a, b)
        if (!chosen.contains('\n')) return wrap(v, "`")
        return v.put(a, b, "```\n$chosen\n```", TextRange(a + 4, b + 4))
    }

    /** A picture's mark, on a line of its own at the cursor. */
    fun picture(v: TextFieldValue, id: String): TextFieldValue {
        val a = v.selection.min
        val t = (if (a == 0 || v.text[a - 1] == '\n') "" else "\n") + "![](vulti:$id)\n"
        return v.put(a, v.selection.max, t, TextRange(a + t.length))
    }

    /**
     * What the field gives back after a key: a Return typed in a list
     * carries the list on. Everything else as typed.
     */
    fun typed(old: TextFieldValue, new: TextFieldValue): TextFieldValue {
        val at = old.selection.start
        if (old.selection.collapsed && new.composition == null && new.text.length == old.text.length + 1 &&
            new.selection.collapsed && new.selection.start == at + 1 && new.text[at] == '\n' &&
            new.text.regionMatches(0, old.text, 0, at) && new.text.regionMatches(at + 1, old.text, at, old.text.length - at)
        ) {
            listReturn(old)?.let { return it }
        }
        if (old.selection.collapsed && new.composition == null && new.text.length == old.text.length - 1 &&
            new.selection.collapsed && new.selection.start == old.selection.start - 1 &&
            new.text.regionMatches(0, old.text, 0, new.selection.start) &&
            new.text.regionMatches(new.selection.start, old.text, old.selection.start, old.text.length - old.selection.start)
        ) {
            backspace(old)?.let { return it }
        }
        return if (new.text == old.text || new.selection != old.selection) caret(old, new) else new
    }

    /**
     * Backspace at the cursor: at the start of an item (or heading, or
     * quote) the mark goes and the line is plain text; just after a hidden
     * mark, the letter before it goes. Null: an ordinary Backspace.
     */
    fun backspace(v: TextFieldValue): TextFieldValue? {
        if (!v.selection.collapsed) return null
        val at = v.selection.start
        if (at == 0) return null
        val t = v.text
        val start = t.lastIndexOf('\n', at - 1) + 1
        val end = t.indexOf('\n', start).let { if (it < 0) t.length else it }
        NoteMarkdown.lineMark.find(t.substring(start, end))?.let { m ->
            if (at == start + m.range.last + 1) return v.put(start, at, "", TextRange(start))
        }
        val hidden = NoteMarkdown.hidden(t)
        val h = hidden.firstOrNull { at - 1 >= it.start && at - 1 < it.end } ?: return null
        var q = h.start - 1
        while (q >= start && hidden.any { q >= it.start && q < it.end }) q--
        if (q < start) return null
        return v.put(q, q + 1, "", TextRange(q))
    }

    /**
     * Where the cursor goes when it would land in [new]: never inside a
     * hidden mark, and on a line with its own mark after it. Moving back
     * past that mark goes to the line above.
     */
    fun caret(old: TextFieldValue, new: TextFieldValue): TextFieldValue {
        if (!new.selection.collapsed) return new
        val p = new.selection.start
        val was = old.selection.start
        val h = NoteMarkdown.hidden(new.text).firstOrNull { p >= it.start && p < it.end && (it.line || p > it.start) } ?: return new
        val to = when {
            h.line && p < was && was <= h.end && h.start > 0 -> h.start - 1
            h.line -> h.end
            p >= was -> h.end
            else -> h.start
        }
        return new.copy(selection = TextRange(to))
    }
}

/**
 * The note's text, styled as it is typed. [pictures]: the pictures that are
 * here, by file entry id. Links open with [openLink] on a tap while the
 * keyboard is down (on the desktop, always).
 */
@Composable
fun NoteEditor(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    pictures: Map<String, ImageBitmap>,
    openLink: (String) -> Unit,
    modifier: Modifier = Modifier,
    linksWhileTyping: Boolean = false,
    maxPictureWidth: Float = 320f,
) {
    val c = MaterialTheme.colorScheme
    val ink = NoteMarkdown.Ink(c.onSurface, c.onSurfaceVariant, c.primary, c.surfaceContainerHigh)
    // Line heights from the font, so a picture's line grows as tall as the picture.
    val base = MaterialTheme.typography.bodyLarge.copy(lineHeight = TextUnit.Unspecified)
    val size = base.fontSize
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var focused by remember { mutableStateOf(false) }
    // A picture's size on the page, in sp (= dp at the normal font size): the note's width at most, 420 tall at most.
    fun shown(id: String): Pair<Float, Float>? {
        val img = pictures[id] ?: return null
        if (img.width <= 0 || img.height <= 0) return null
        var w = min(img.width.toFloat(), maxPictureWidth)
        var h = w * img.height / img.width
        if (h > 420f) { h = 420f; w = h * img.width / img.height }
        return w to h
    }
    val shownText = remember(value.text, ink, pictures, maxPictureWidth) {
        NoteMarkdown.look(value.text, ink, size) { id -> shown(id)?.second }.shown()
    }
    // What the page shows, the marks hidden: taps and drawing are on this.
    val styled = shownText.text
    BasicTextField(
        value = value,
        onValueChange = { onValueChange(NoteEdits.typed(value, it)) },
        textStyle = base.merge(TextStyle(color = c.onSurface)),
        cursorBrush = SolidColor(c.primary),
        visualTransformation = { shownText },
        onTextLayout = { layout = it },
        modifier = modifier
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown || !(e.isCtrlPressed || e.isMetaPressed)) return@onPreviewKeyEvent false
                val next = when (e.key) {
                    Key.B -> NoteEdits.wrap(value, "**")
                    Key.I -> NoteEdits.wrap(value, "*")
                    Key.K -> NoteEdits.link(value)
                    Key.X -> if (e.isShiftPressed) NoteEdits.wrap(value, "~~") else null
                    Key.L -> if (e.isShiftPressed) NoteEdits.line(value, NoteEdits.Line.CHECK) else null
                    else -> null
                } ?: return@onPreviewKeyEvent false
                onValueChange(next)
                true
            }
            .pointerInput(styled, focused) {
                // A tap on a checklist's box ticks it without moving the cursor there.
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val l = layout ?: return@awaitEachGesture
                    val at = l.getOffsetForPosition(down.position)
                    if (at >= styled.length) return@awaitEachGesture
                    val box = l.getBoundingBox(at)
                    val near = down.position.x in (box.left - 24f)..(box.right + 24f) &&
                        down.position.y in (box.top - 8f)..(box.bottom + 8f)
                    if (!near) return@awaitEachGesture
                    val check = styled.getStringAnnotations(NoteMarkdown.CHECK, (at - 1).coerceAtLeast(0), at + 1).firstOrNull()
                    val link = if (!focused || linksWhileTyping) styled.getStringAnnotations(NoteMarkdown.LINK, at, at + 1).firstOrNull() else null
                    if (check == null && link == null) return@awaitEachGesture
                    down.consume()
                    val up = withTimeoutOrNull(600) { waitForUpOrCancellation(PointerEventPass.Initial) }
                    if (up == null) return@awaitEachGesture
                    up.consume()
                    if (check != null) onValueChange(NoteEdits.toggleCheck(value, check.item.toInt()))
                    else if (link != null) openLink(link.item)
                }
            }
            .drawBehind {
                val l = layout ?: return@drawBehind
                if (l.layoutInput.text.length != styled.length) return@drawBehind
                val em = size.toPx()
                styled.getStringAnnotations(NoteMarkdown.DRAWN, 0, styled.length).forEach { a ->
                    val box = l.getBoundingBox(a.start)
                    val line = l.getLineForOffset(a.start)
                    val top = l.getLineTop(line)
                    val bottom = l.getLineBottom(line)
                    // The middle of the line's capitals.
                    val mid = l.getLineBaseline(line) - em * 0.35f
                    // Each stands at the line's start, in the em space before the words.
                    val cx = box.left + em * 0.58f
                    when (a.item) {
                        "bullet" -> drawCircle(ink.gold, radius = em * 0.16f, center = Offset(cx, mid))
                        "check" -> drawCircle(ink.muted.copy(alpha = 0.7f), radius = em * 0.55f, center = Offset(cx, mid),
                            style = Stroke(width = 1.4.dp.toPx()))
                        "checked" -> {
                            val r = em * 0.575f
                            drawCircle(ink.gold, radius = r, center = Offset(cx, mid))
                            val tick = Path().apply {
                                moveTo(cx - r * 0.44f, mid + r * 0.04f)
                                lineTo(cx - r * 0.12f, mid + r * 0.36f)
                                lineTo(cx + r * 0.46f, mid - r * 0.32f)
                            }
                            drawPath(tick, Color.White, style = Stroke(width = maxOf(1.6.dp.toPx(), r * 0.22f), cap = StrokeCap.Round,
                                join = StrokeJoin.Round))
                        }
                        "quote" -> drawRect(ink.gold.copy(alpha = 0.55f), topLeft = Offset(box.left + 2.dp.toPx(), top + 1f),
                            size = Size(3.dp.toPx(), bottom - top - 2f))
                        "rule" -> drawRect(ink.faint, topLeft = Offset(0f, ((top + bottom) / 2).roundToInt() - 0.5f),
                            size = Size(this.size.width, 1.dp.toPx()))
                    }
                }
                styled.getStringAnnotations(NoteMarkdown.PICTURE, 0, styled.length).forEach { a ->
                    val img = pictures[a.item] ?: return@forEach
                    val (w, h) = shown(a.item) ?: return@forEach
                    val line = l.getLineForOffset(a.start)
                    val top = l.getLineTop(line) + 4.dp.toPx()
                    val room = l.getLineBottom(line) - top - 4.dp.toPx()
                    if (room < 20f) return@forEach
                    val scale = minOf(1f, room / h.sp.toPx())
                    val dst = IntSize((w.sp.toPx() * scale).roundToInt(), (h.sp.toPx() * scale).roundToInt())
                    val path = Path().apply {
                        addRoundRect(RoundRect(0f, top, dst.width.toFloat(), top + dst.height, CornerRadius(10.dp.toPx())))
                    }
                    clipPath(path) {
                        drawImage(img, dstOffset = IntOffset(0, top.roundToInt()), dstSize = dst)
                    }
                }
            },
    )
}

/** The formatting buttons: over the keyboard on Android, along the top on the desktop. */
@Composable
fun NoteFormatBar(value: TextFieldValue, onValueChange: (TextFieldValue) -> Unit, picture: (() -> Unit)?,
                  modifier: Modifier = Modifier) {
    val gold = MaterialTheme.colorScheme.primary
    @Composable
    fun tool(label: String, style: SpanStyle = SpanStyle(), edit: () -> TextFieldValue?) {
        TextButton(onClick = { edit()?.let(onValueChange) }, modifier = Modifier.heightIn(min = 40.dp).widthIn(min = 44.dp)) {
            Text(AnnotatedString(label, style), color = gold, style = MaterialTheme.typography.titleMedium)
        }
    }
    Row(modifier.horizontalScroll(rememberScrollState())) {
        tool("H", SpanStyle(fontWeight = FontWeight.Bold)) { NoteEdits.line(value, NoteEdits.Line.HEADING) }
        tool("B", SpanStyle(fontWeight = FontWeight.Bold)) { NoteEdits.wrap(value, "**") }
        tool("I", SpanStyle(fontStyle = FontStyle.Italic)) { NoteEdits.wrap(value, "*") }
        tool("S", SpanStyle(textDecoration = TextDecoration.LineThrough)) { NoteEdits.wrap(value, "~~") }
        tool("☐") { NoteEdits.line(value, NoteEdits.Line.CHECK) }
        tool("•") { NoteEdits.line(value, NoteEdits.Line.BULLET) }
        tool("1.") { NoteEdits.line(value, NoteEdits.Line.NUMBER) }
        tool("❝") { NoteEdits.line(value, NoteEdits.Line.QUOTE) }
        tool("</>", SpanStyle(fontFamily = FontFamily.Monospace)) { NoteEdits.code(value) }
        tool(tr("Link")) { NoteEdits.link(value) }
        tool(tr("Table")) { NoteEdits.table(value) }
        if (picture != null) tool(tr("Picture")) { picture(); null }
    }
}
