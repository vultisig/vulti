// A few flows through the real screens, on FakeActions: what is typed and
// clicked reaches the actions, and the screens follow the state.
@file:OptIn(ExperimentalTestApi::class)

package com.vulti.desktop.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.vulti.desktop.core.Help
import com.vulti.desktop.core.Pill
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiFlowTest {
    private fun run(state: UiState, block: androidx.compose.ui.test.DesktopComposeUiTest.(FakeActions) -> Unit) =
        runDesktopComposeUiTest(700, 900) {
            val fake = FakeActions(state)
            mainClock.autoAdvance = false
            setContent { VultiApp(fake.state, fake, FixedEnv) }
            mainClock.advanceTimeBy(600)
            block(fake)
        }

    @Test
    fun searchFiltersTheList() = run(Fixtures.unlocked()) { fake ->
        onNodeWithTag("row-a3").assertExists()
        onNodeWithTag("search").performTextInput("mail")
        mainClock.advanceTimeBy(300)
        assertTrue("setQuery:mail" in fake.calls)
        onNodeWithTag("row-a2").assertExists()
        onNodeWithTag("row-a3").assertDoesNotExist()
        onNodeWithTag("row-f1").assertDoesNotExist()
    }

    @Test
    fun pillShowsOnlyTheDecoy() = run(Fixtures.unlocked()) { fake ->
        onNodeWithTag("pill-DECOY").performClick()
        mainClock.advanceTimeBy(300)
        assertEquals(Pill.DECOY, fake.state.pill)
        onNodeWithTag("row-a4").assertExists()
        onNodeWithTag("row-a1").assertDoesNotExist()
    }

    @Test
    fun vaultNameIsMasked() = run(UiState(screen = Screen.VaultName)) { fake ->
        onNodeWithTag("vaultName").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        onNodeWithTag("vaultName").performTextInput("example-name")
        mainClock.advanceTimeBy(300)
        // Dots on the screen, never the name.
        onNodeWithTag("vaultName").assert(SemanticsMatcher("shows dots only") { n ->
            n.config[SemanticsProperties.EditableText].text.let { it.length == 12 && it.all { c -> c == '•' } }
        })
        onNodeWithText("Unlock").performClick()
        assertTrue("unlock:example-name" in fake.calls, fake.calls.toString())
    }

    @Test
    fun getIsForTheTypedSite() = run(Fixtures.locked) { fake ->
        onNodeWithText("Get").assertIsNotEnabled()
        onNodeWithTag("get").performTextInput("bank")
        mainClock.advanceTimeBy(300)
        onNodeWithText("Get").assertIsEnabled().performClick()
        assertTrue("get:bank" in fake.calls)
    }

    @Test
    fun helpOpensAndCloses() = run(Fixtures.locked) { fake ->
        onNodeWithText("How Vulti works").assertDoesNotExist()
        fake.showHelp(Help.INTRO)
        mainClock.advanceTimeBy(300)
        onNodeWithText("How Vulti works").assertExists()
        onNodeWithText("Got it").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("closeHelp" in fake.calls)
        onNodeWithText("How Vulti works").assertDoesNotExist()
    }

    @Test
    fun deleteAsksFirst() = run(Fixtures.unlocked(screen = Screen.Detail("a2"))) { fake ->
        onNodeWithText("Delete").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Delete mail.example?").assertExists()
        assertTrue(fake.calls.none { it.startsWith("delete:") })
        onAllNodesWithText("Delete")[1].performClick()
        assertTrue("delete:a2" in fake.calls, fake.calls.toString())
    }

    @Test
    fun sharedSwitchIsOffWhileShareAll() = run(Fixtures.unlocked(screen = Screen.Detail("a3")).copy(shareAll = true)) { fake ->
        onNodeWithTag("shared").performClick()
        onNodeWithTag("decoy").performClick()
        assertTrue(fake.calls.none { it.startsWith("setShared") }, fake.calls.toString())
        assertTrue("setInDecoy:a3:true" in fake.calls, fake.calls.toString())
    }

    @Test
    fun generatorShowsStrength() = run(Fixtures.unlocked(screen = Screen.Edit(null))) { _ ->
        onNodeWithTag("strength").assertDoesNotExist()
        onNodeWithTag("generate").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithTag("strength").assertExists()
        onNodeWithText("Generate another").assertExists()
    }

    @Test
    fun reminderSwitchInSettings() = run(Fixtures.unlocked(screen = Screen.Settings)) { fake ->
        onNodeWithText("Remind me about unsynced passwords").assertExists()
        onNodeWithTag("remindUnsynced").assertIsSelected()
        onNodeWithTag("remindUnsynced").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("setRemindUnsynced:false" in fake.calls, fake.calls.toString())
        onNodeWithTag("remindUnsynced").assertIsNotSelected()
    }

    @Test
    fun memberShowsWhenItWasUpdated() = run(Fixtures.locked.copy(sharedBy = "Robin Example", sharedUpdatedMs = Fixtures.NOW - 3 * 60_000)) { _ ->
        val text = onNodeWithTag("sharedBy", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].joinToString { it.text }
        assertTrue(text.startsWith("Shared by Robin Example · Updated "), text)
    }

    @Test
    fun createVaultOffersTwoDevicesFirst() = run(UiState(screen = Screen.NoVault)) { fake ->
        onNodeWithTag("devices-1").assertIsSelected()
        onNodeWithText(com.vulti.desktop.core.TWO_DEVICES_LINE).assertExists()
        onNodeWithText(com.vulti.desktop.core.TWO_DEVICES_HINT).assertExists()
        onNodeWithTag("vaultNameAgain").performTextInput("example")
        mainClock.advanceTimeBy(300)
        onNodeWithTag("devices-2").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText(com.vulti.desktop.core.THREE_DEVICES_LINE).assertExists()
        onNodeWithText("Create vault").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("createVault:false" in fake.calls, "${fake.calls}")
        onNodeWithTag("devices-1").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Create vault").performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("createVault:true" in fake.calls, "${fake.calls}")
    }

    @Test
    fun keyFormPictureFirstThenQrNeedsItsPassphrase() = run(Fixtures.unlocked(screen = Screen.KeyForm)) { fake ->
        onNodeWithTag("keyForm-1").assertIsSelected()
        onNodeWithText("Make key").assertIsEnabled()
        onNodeWithTag("keyForm-2").performClick()
        mainClock.advanceTimeBy(300)
        onNodeWithText("Make key").assertIsNotEnabled()
        onNodeWithTag("passphrase").performTextInput("a long passphrase")
        onNodeWithTag("passphraseAgain").performTextInput("a long passphrase")
        mainClock.advanceTimeBy(300)
        onNodeWithText("Make key").assertIsEnabled().performClick()
        mainClock.advanceTimeBy(300)
        assertTrue("makeEmergencyKey:false" in fake.calls, "${fake.calls}")
    }

    @Test
    fun listSaysTheKeyIsNotSaved() = run(Fixtures.unlocked().copy(keyNotSaved = true)) { _ ->
        onNodeWithTag("keyNotSaved").assertExists()
        onNodeWithText("${com.vulti.desktop.core.KEY_NOT_SAVED} ${com.vulti.desktop.core.KEY_EXPORT_FROM_PHONE}").assertExists()
    }
}
