package com.vulti.notes

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.sp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The note editor's edits (shared by Android and the desktop app), and a note's title. */
class NoteEditsTest {
    private fun v(t: String, a: Int, b: Int = a) = TextFieldValue(t, TextRange(a, b))

    @Test fun boldWrapsAndUnwraps() {
        val on = NoteEdits.wrap(v("hello world", 6, 11), "**")
        assertEquals("hello **world**", on.text)
        assertEquals("hello world", NoteEdits.wrap(on, "**").text)
        val empty = NoteEdits.wrap(v("ab", 1), "*")
        assertEquals("a**b", empty.text)
        assertEquals(TextRange(2), empty.selection)
    }

    @Test fun listsGoOnAndOff() {
        val n = NoteEdits.line(v("one\ntwo\nthree", 0, 13), NoteEdits.Line.NUMBER)
        assertEquals("1. one\n2. two\n3. three", n.text)
        assertEquals("one\ntwo\nthree", NoteEdits.line(n.copy(selection = TextRange(0, n.text.length)), NoteEdits.Line.NUMBER).text)
        assertEquals("- [ ] milk\n- [ ] eggs", NoteEdits.line(v("milk\neggs", 0, 9), NoteEdits.Line.CHECK).text)
        assertEquals("- [ ] a\n- [ ] b", NoteEdits.line(v("- a\n* b", 0, 7), NoteEdits.Line.CHECK).text)
    }

    @Test fun headingSteps() {
        var x = v("Title", 0)
        val seen = mutableListOf<String>()
        repeat(4) { x = NoteEdits.line(x, NoteEdits.Line.HEADING); seen += x.text }
        assertEquals(listOf("# Title", "## Title", "### Title", "Title"), seen)
    }

    @Test fun returnCarriesTheListOn() {
        val next = NoteEdits.listReturn(v("- [ ] milk", 10))!!
        assertEquals("- [ ] milk\n- [ ] ", next.text)
        assertEquals("- [ ] milk\n", NoteEdits.listReturn(next)!!.text)
        assertEquals("9) nine\n10) ", NoteEdits.listReturn(v("9) nine", 7))!!.text)
        assertNull(NoteEdits.listReturn(v("plain", 5)))
        assertNull(NoteEdits.listReturn(v("# Head", 6)))
        // As the field reports it: a Return typed at the end of an item.
        val typed = NoteEdits.typed(v("- a", 3), v("- a\n", 4))
        assertEquals("- a\n- ", typed.text)
    }

    @Test fun checkTicks() {
        val ticked = NoteEdits.toggleCheck(v("- [ ] milk", 0), 2)
        assertEquals("- [x] milk", ticked.text)
        assertEquals("- [ ] milk", NoteEdits.toggleCheck(ticked, 2).text)
    }

    @Test fun linkTableAndPicture() {
        val l = NoteEdits.link(v("see docs", 4, 8))
        assertEquals("see [docs](https://)", l.text)
        assertEquals("https://", l.text.substring(l.selection.min, l.selection.max))
        assertEquals("x\n| Column | Column |\n| --- | --- |\n|  |  |\n", NoteEdits.table(v("x", 1)).text)
        assertEquals("a\n![](vulti:ab12)\n", NoteEdits.picture(v("a", 1), "ab12").text)
        assertEquals(listOf("ab12"), NoteMarkdown.pictureIds("a\n![](vulti:ab12)\nb"))
    }

    @Test fun titles() {
        assertEquals("Bank site old", NoteMarkdown.title("\n\n# **Bank** [site](https://x.y) ~~old~~\nmore"))
        assertEquals("Buy milk", NoteMarkdown.title("- [ ] Buy milk"))
        assertEquals("Real", NoteMarkdown.title("---\nReal"))
        assertEquals("# Wifi\n\npw here", NoteMarkdown.opening("Wifi", "pw here"))
        assertEquals("# Groceries\n- eggs", NoteMarkdown.opening("Groceries", "# Groceries\n- eggs"))
        assertNull(NoteMarkdown.openable("javascript:alert(1)"))
    }

    private fun shown(t: String) = NoteMarkdown.look(t, NoteMarkdown.Ink.plain, 16.sp) { null }.shown()

    @Test fun marksAreHidden() {
        val bold = shown("a **b** c")
        assertEquals("a b c", bold.text.text)
        // The cursor after "a " goes inside the bold; after "b", before its closing mark.
        assertEquals(4, bold.offsetMapping.transformedToOriginal(2))
        assertEquals(5, bold.offsetMapping.transformedToOriginal(3))
        assertEquals(3, bold.offsetMapping.originalToTransformed(7))
        val list = shown("- [ ] milk\n- eggs\n[site](https://x.y)")
        assertEquals("\u2003\u2002milk\n\u2003\u2002eggs\nsite", list.text.text)
        assertEquals("2", list.text.getStringAnnotations(NoteMarkdown.CHECK, 0, 1).single().item)
        assertEquals("check", list.text.getStringAnnotations(NoteMarkdown.DRAWN, 0, 1).single().item)
        assertEquals("bullet", list.text.getStringAnnotations(NoteMarkdown.DRAWN, 7, 8).single().item)
        // Typed Markdown, word for word, is what is saved: only the page hides the marks.
        assertEquals(listOf(0, 6), (0..1).map { list.offsetMapping.transformedToOriginal(it * 2) })
    }

    @Test fun cursorStepsAroundMarks() {
        val t = "- [ ] milk\n- eggs"
        assertEquals(TextRange(6), NoteEdits.caret(v(t, 5), v(t, 0)).selection)
        // Back from an item's start: the end of the line above.
        assertEquals(TextRange(10), NoteEdits.caret(v(t, 13), v(t, 11)).selection)
        val b = "a **bold** c"
        assertEquals(TextRange(4), NoteEdits.caret(v(b, 2), v(b, 3)).selection)
        assertEquals(TextRange(8), NoteEdits.caret(v(b, 10), v(b, 9)).selection)
    }

    @Test fun backspaceClearsAMark() {
        assertEquals("milk", NoteEdits.typed(v("- [ ] milk", 6), v("- [ ]milk", 5)).text)
        assertEquals("Head", NoteEdits.typed(v("## Head", 3), v("##Head", 2)).text)
        val bold = NoteEdits.typed(v("a **bold** c", 4), v("a *bold** c", 3))
        assertEquals("a**bold** c", bold.text)
        assertEquals("plai", NoteEdits.typed(v("plain", 5), v("plai", 4)).text)
    }
}
