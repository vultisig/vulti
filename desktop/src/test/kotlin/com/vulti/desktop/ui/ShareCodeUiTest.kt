// The share code's Copy code and Send code… (docs/APP-UI.md "Sharing"): only
// on the share code, a secret copy or a new email; other codes (unlock,
// setup) offer neither.
package com.vulti.desktop.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.vulti.desktop.core.Screen
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ShareCodeUiTest {
    @Test
    fun shareCodeCopies() = uiTest(Fixtures.unlocked(screen = Screen.ShowCode("Scan with their device", "VULTI1:EXAMPLE-ONLY-SHARE", copyable = true))) { fake ->
        onNodeWithText("Keep this open until they answer.").assertExists()
        onNodeWithText("Copy code").performClick()
        assertEquals(listOf("copy:true"), fake.calls.filter { it.startsWith("copy") })
        onNodeWithText("Send code…").performClick()
        assertEquals(listOf("sendCode:VULTI1:EXAMPLE-ONLY-SHARE"), fake.calls.filter { it.startsWith("sendCode") })
    }

    @Test
    fun sendCodeIsAnEmailWithTheCode() = assertEquals(
        "mailto:?subject=Vulti%20share%20code&body=VULTI1%3AA%2BB%20C", com.vulti.desktop.core.sendCodeMail("VULTI1:A+B C"))

    @Test
    fun unlockCodeHasNoCopy() = uiTest(Fixtures.locked.copy(screen = Screen.ShowCode("Scan with your other device", "VULTI1:EXAMPLE-ONLY-UNLOCK"))) {
        onNodeWithText("Scan with your other device").assertExists()
        onNodeWithText("Copy code").assertDoesNotExist()
        onNodeWithText("Send code…").assertDoesNotExist()
    }
}
