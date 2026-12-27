package com.vulti.desktop.core

import com.vulti.engine.HelpPages
import com.vulti.engine.HelpPages.Span
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The site's help.json (scripts/build-help.py) as the apps read it. */
class HelpPagesTest {
    private val json = File("../site/help.json").readText()

    @Test fun readsTheSitesPages() {
        val h = HelpPages.parse(json)
        assertTrue(h.topics.size >= 20)
        assertNotNull(h.topic("emergency"))
        assertTrue(h.groups.first().second.isNotEmpty())
        assertTrue(h.privacy.body.isNotEmpty() && h.terms.body.isNotEmpty())
        // Every link to another topic goes somewhere.
        val links = h.topics.flatMap { t -> (t.use + t.tech).flatMap { b ->
            when (b) {
                is HelpPages.Block.Para -> listOf(b.text)
                is HelpPages.Block.Bullets -> b.items
                else -> emptyList()
            }
        } }.flatMap { HelpPages.spans(it) }.mapNotNull { it.link }.filter { it.startsWith("#") }
        assertTrue(links.isNotEmpty())
        links.forEach { assertNotNull(h.topic(it.drop(1)), it) }
    }

    @Test fun linksOpenOnlyTheWeb() {
        assertEquals("https://example.com/a", HelpPages.address("https://example.com/a"))
        assertEquals("https://vulti.org/audit.html", HelpPages.address("audit.html"))
        for (bad in listOf("http://example.com", "file:///sdcard/a", "intent://x#Intent;end", "tel:123", "javascript:alert(1)"))
            assertEquals(null, HelpPages.address(bad), bad)
    }

    @Test fun inlineMarks() {
        assertEquals(listOf(Span("Choose "), Span("Add vault", bold = true), Span(".")), HelpPages.spans("Choose **Add vault**."))
        assertEquals(listOf(Span("see "), Span("Emergency key", link = "#emergency")), HelpPages.spans("see [Emergency key](#emergency)"))
        assertEquals(listOf(Span("a "), Span("x*y", code = true), Span(" [b] *c*")), HelpPages.spans("a `x*y` \\[b\\] \\*c\\*"))
        assertEquals(listOf(Span("Settings, ", bold = true), Span("Rename", bold = true, link = "#name")),
            HelpPages.spans("**Settings, [Rename](#name)**"))
    }
}
