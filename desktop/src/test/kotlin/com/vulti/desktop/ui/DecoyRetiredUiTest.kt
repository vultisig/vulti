// Settings, "Use retired logins as decoy" (docs/APP-UI.md "Decoy vault"):
// the switch reaches the action, and while it is on a retired login's own
// "Show in decoy" is on and disabled; other logins keep theirs.
package com.vulti.desktop.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.vulti.desktop.core.Screen
import com.vulti.desktop.core.UiState
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DecoyRetiredUiTest {
    /** a3 retired, with the setting on: the decoy shows it. */
    private fun retiredOn(screen: Screen): UiState {
        val s = Fixtures.unlocked(screen = screen)
        return s.copy(entries = s.entries.map { if (it.id == "a3") it.copy(retiredAt = 5uL) else it },
            decoyRetired = true, decoyIds = s.decoyIds + "a3")
    }

    @Test
    fun settingsSwitchTurnsItOn() = uiTest(Fixtures.unlocked(screen = Screen.Settings)) { fake ->
        onNodeWithTag("decoyRetired").performScrollTo().performClick()
        assertTrue("setDecoyRetired:true" in fake.calls, fake.calls.toString())
    }

    @Test
    fun retiredLoginsSwitchIsDisabledWhileOn() = uiTest(retiredOn(Screen.Detail("a3"))) { fake ->
        onNodeWithTag("decoy").performScrollTo().assertIsNotEnabled().performClick()
        assertTrue(fake.calls.none { it.startsWith("setInDecoy") }, fake.calls.toString())
    }

    @Test
    fun otherLoginsKeepTheirSwitch() = uiTest(retiredOn(Screen.Detail("a1"))) { fake ->
        onNodeWithTag("decoy").performScrollTo().assertIsEnabled().performClick()
        assertTrue("setInDecoy:a1:true" in fake.calls, fake.calls.toString())
    }
}
