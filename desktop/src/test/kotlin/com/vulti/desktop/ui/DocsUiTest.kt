// Settings, About: Docs, Privacy and Terms drawn from site/help.json, the
// error state with no copy, and the About rows.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.vulti.desktop.core.DocsState
import com.vulti.desktop.core.Screen
import com.vulti.engine.HelpPages
import com.vulti.engine.HelpPages.Kind
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

class DocsUiTest {
    private val help = HelpPages.parse(File("../site/help.json").readText())
    private val loaded = Fixtures.locked.copy(docs = DocsState(help))

    @Test
    fun noCopyNoNetwork() = uiTest(Fixtures.locked.copy(screen = Screen.Docs(Kind.PRIVACY), docs = DocsState(failed = true))) { fake ->
        onNodeWithText("Couldn't load. Check the connection.").assertExists()
        onNodeWithText("Try again").performClick()
        onNodeWithText("Open in browser").performClick()
        assertTrue("reloadDocs" in fake.calls)
        assertTrue("openSite:${HelpPages.BASE}privacy.html" in fake.calls, fake.calls.toString())
    }

    @Test
    fun listTopicAndHowItWorks() = uiTest(loaded.copy(screen = Screen.Docs(Kind.DOCS)), height = 1400) { fake ->
        val t = help.topics.first { it.tech.isNotEmpty() }
        onNodeWithText(help.groups.first().first).assertExists()
        onNodeWithTag("topic:${t.id}").performScrollTo().performClick()
        mainClock.advanceTimeBy(600)
        assertTrue("openDocs:DOCS:${t.id}" in fake.calls)
        onNodeWithText("How to use").assertExists()
        onNodeWithTag("howItWorks").performScrollTo().performClick()
        mainClock.advanceTimeBy(300)
        val tech = t.tech.filterIsInstance<HelpPages.Block.Para>().first().text
        onNodeWithText(HelpPages.spans(tech).joinToString("") { it.text }).assertExists()
    }

    @Test
    fun privacyShowsUpdatedAndNote() = uiTest(loaded.copy(screen = Screen.Docs(Kind.PRIVACY))) {
        onNodeWithText(help.privacy.title).assertExists()
        onNodeWithText(help.privacy.updated).assertExists()
        help.privacy.note?.let { onNodeWithText(it).assertExists() }
    }

    @Test
    fun aboutRowsOpenThePages() = uiTest(Fixtures.unlocked().copy(screen = Screen.Settings), height = 3000) { fake ->
        onNodeWithTag("about:TERMS").performScrollTo().performClick()
        assertTrue("openDocs:TERMS:null" in fake.calls, fake.calls.toString())
        onNodeWithText("Version").performScrollTo().assertExists()
    }
}
