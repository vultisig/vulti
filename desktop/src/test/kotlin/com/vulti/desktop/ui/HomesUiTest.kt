// Two vaults on this computer, on screen (docs/APP-UI.md "Homes"): (+) and
// Add another vault, the other vault's logo with its Inbox number, the
// colour picker, the 2FA ask in its vault's colour, and every colour's
// scheme keeping 4.5:1.
package com.vulti.desktop.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.vulti.desktop.core.CodeAskState
import com.vulti.desktop.core.HomesUi
import com.vulti.desktop.core.Screen
import com.vulti.engine.HomeColour
import com.vulti.engine.HomeTones
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class HomesUiTest {
    @Test
    fun oneVaultHasAPlusThatOffersAnotherVault() = uiTest(Fixtures.locked.copy(homes = HomesUi(canAdd = true))) { fake ->
        onNodeWithTag("otherLogo").assertDoesNotExist()
        onNodeWithContentDescription("Vulti").assertExists()
        onNodeWithText("VULTI").assertDoesNotExist()
        onNodeWithContentDescription("Add another vault").assertExists()
        onNodeWithTag("addAnotherVault").performClick()
        mainClock.advanceTimeBy(600)
        onNodeWithText("Add another vault").assertExists()
        onNodeWithText("Keep a second vault on this device, apart from this one. Each has its own code, decoy and inbox.").assertExists()
        onNodeWithTag("addAnotherScan").assertExists()
        onNodeWithTag("addAnotherAdd").performClick()
        mainClock.advanceTimeBy(600)
        assertEquals(listOf("addAnotherVault:false"), fake.calls.filter { it.startsWith("addAnotherVault") })
        onNodeWithText("Keep a second vault on this device, apart from this one. Each has its own code, decoy and inbox.").assertDoesNotExist()
    }

    @Test
    fun noPlusWithNoVaultOrWhenItIsNotOffered() = uiTest(Fixtures.locked.copy(homes = HomesUi())) { _ ->
        onNodeWithTag("addAnotherVault").assertDoesNotExist()
        onNodeWithTag("otherLogo").assertDoesNotExist()
    }

    @Test
    fun twoVaultsShowTheOtherLogoWithItsInboxNumber() =
        uiTest(Fixtures.locked.copy(homes = HomesUi(front = 0, colour = "gold", other = "teal", otherInbox = 3))) { fake ->
            onNodeWithTag("addAnotherVault").assertDoesNotExist()
            onNodeWithContentDescription("Your other vault, 3 in its Inbox").assertExists()
            onNodeWithTag("otherInbox", useUnmergedTree = true).assertExists()
            // Whole, 64dp, its centre at 75% of the window's width, level with the 128dp logo's centre; below the Inbox button.
            val edge = onRoot().fetchSemanticsNode().boundsInRoot.right
            val box = onNodeWithTag("otherLogo").fetchSemanticsNode().boundsInRoot
            val front = onNodeWithTag("frontLogo", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val inbox = onNodeWithTag("inbox").fetchSemanticsNode().boundsInRoot
            val dp = density.density
            assertEquals(64f * dp, box.width, 1f); assertEquals(64f * dp, box.height, 1f)
            assertEquals(128f * dp, front.width, 1f)
            assertEquals(0.75f * edge, box.center.x, 1.5f)
            assertEquals(front.center.x, edge / 2f, 1.5f)
            assertEquals(front.center.y, box.center.y, 1f)
            assertTrue(!box.overlaps(inbox) && !box.overlaps(front), "it covers neither the Inbox button nor the logo")
            assertTrue(inbox.left <= 16f * dp && inbox.top <= 16f * dp, "the Inbox button is at the top left, as with one vault")
            // A click at its centre, and near each corner of it, brings the other vault to the front.
            onRoot().performTouchInput { click(box.center) }
            onRoot().performTouchInput { click(Offset(box.left + 3f, box.top + 3f + 14f * dp)) }
            onRoot().performTouchInput { click(Offset(box.right - 3f, box.bottom - 3f)) }
            mainClock.advanceTimeBy(600)
            assertEquals(3, fake.calls.count { it == "switchHome" }, "the whole logo takes the click")
            onRoot().performTouchInput { click(Offset(box.left - 8f * dp, box.center.y)) }
            mainClock.advanceTimeBy(600)
            assertEquals(3, fake.calls.count { it == "switchHome" })
        }

    @Test
    fun theColourPickerGreysTheOtherVaultsColour() =
        // As it opens for a vault being added: not two vaults yet; the first vault's colour is in use.
        uiTest(Fixtures.locked.copy(homes = HomesUi(front = 0, colour = "teal", inUse = "gold", picking = true))) { fake ->
            onNodeWithTag("otherLogo").assertDoesNotExist()
            onNodeWithText("Pick a colour for this vault").assertExists()
            onNodeWithText("In use").assertExists()
            onNodeWithContentDescription("Gold, in use").assertExists()
            onNodeWithContentDescription("Teal, chosen").assertExists()
            onNodeWithTag("colour-gold").performClick()
            onNodeWithTag("colour-violet").performClick()
            mainClock.advanceTimeBy(600)
            assertEquals(listOf("setColour:violet"), fake.calls.filter { it.startsWith("setColour") }, "the colour in use cannot be picked")
            onNodeWithContentDescription("Violet, chosen").assertExists()
            onNodeWithTag("colourDone").performClick()
            mainClock.advanceTimeBy(600)
            assertTrue("colourPicked" in fake.calls)
            onNodeWithText("Pick a colour for this vault").assertDoesNotExist()
        }

    @Test
    fun a2faAskFromTheOtherVaultHasItsLogo() =
        uiTest(Fixtures.locked.copy(homes = HomesUi(front = 0, colour = "gold", other = "teal"),
            codeAsk = CodeAskState("bank.example", "me", home = 1))) { _ ->
            onNodeWithText("bank.example").assertExists()
            onNodeWithContentDescription("Teal vault").assertExists()
        }

    @Test
    fun theAddFormHasNoSaveToAVaultEvenWithTwo() =
        uiTest(Fixtures.locked.copy(screen = Screen.AddLocked(site = "shop.example"), homes = HomesUi(front = 0, colour = "gold", other = "teal"))) { _ ->
            onNodeWithTag("saveTo-0").assertDoesNotExist()
            onNodeWithTag("saveTo-1").assertDoesNotExist()
        }

    @Test
    fun storageUnreadReplacesTheLockedHome() = uiTest(Fixtures.locked.copy(homes = HomesUi(unread = true))) { fake ->
        onNodeWithText("Vulti could not read its storage. Unlock this device and open Vulti again.").assertExists()
        onNodeWithTag("frontLogo", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag("addAnotherVault").assertDoesNotExist()
        onNodeWithTag("storageRetry").performClick()
        mainClock.advanceTimeBy(600)
        assertTrue("retryStorage" in fake.calls)
    }

    private fun contrast(a: Color, b: Color) = HomeTones.contrast(a.toArgb() and 0xFFFFFF, b.toArgb() and 0xFFFFFF)

    @Test
    fun everyColoursSchemeKeepsItsContrast() {
        assertEquals(Color(0xFF7D581D), homeScheme(HomeColour.GOLD, false).primary, "gold is the scheme the app always had")
        assertEquals(Color(0xFFE9C088), homeScheme(HomeColour.GOLD, true).primary)
        assertEquals(homeScheme(HomeColour.GOLD, false).primary, homeScheme("plaid", false).primary, "an unknown name is gold")
        for (c in HomeColour.ALL) for (dark in listOf(false, true)) {
            val s = homeScheme(c, dark)
            val pairs = listOf(
                "text on the accent" to (s.onPrimary to s.primary),
                "text on the accent's container" to (s.onPrimaryContainer to s.primaryContainer),
                "the accent on the surface" to (s.primary to s.surface),
                "text on the surface" to (s.onSurface to s.surface),
                "quiet text on the surface" to (s.onSurfaceVariant to s.surface),
                "quiet text on the highest container" to (s.onSurfaceVariant to s.surfaceContainerHighest),
                "text on the tonal container" to (s.onSecondaryContainer to s.secondaryContainer),
                "text on the third accent" to (s.onTertiary to s.tertiary),
                "text on the secondary" to (s.onSecondary to s.secondary),
            )
            for ((what, p) in pairs) assertTrue(contrast(p.first, p.second) >= 4.5, "$c ${if (dark) "dark" else "light"}: $what is ${contrast(p.first, p.second)}")
            if (c != HomeColour.GOLD) assertTrue(s.primary != homeScheme(HomeColour.GOLD, dark).primary, "$c has its own accent")
        }
    }
}
