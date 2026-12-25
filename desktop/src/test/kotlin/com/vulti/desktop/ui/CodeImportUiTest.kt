// Import codes (docs/APP-UI.md "Importing one-time codes"): what the sheet
// shows for a code the user places is what Import does with it.
package com.vulti.desktop.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.vulti.desktop.core.CodeImportSheet
import com.vulti.engine.CodeImport
import com.vulti.engine.PasswordImport
import uniffi.vulti_ffi.Totp
import uniffi.vulti_ffi.TotpAlgorithm
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class CodeImportUiTest {
    private fun code(account: String, secret: String) = Totp(secret, "GitHub", account, 6u, 30u, TotpAlgorithm.SHA1)
    private fun login(username: String) = PasswordImport.newEntry("github.com", username, "p")
    private val jo = login("jo")
    private val al = login("al")
    private val bo = login("bo")
    private val entries = listOf(jo, al, bo, login("has").copy(totp = code("has", "GEZDGNBVGY3TQOJQ")))
    /** The first two are the user's to place; bo's goes to its login by itself. */
    private val codes = listOf(code("", "JBSWY3DPEHPK3PXP"), code("", "MZXW6YTBOI"), code("bo", "KRSXG5CTMVRXEZLU"))

    @Test
    fun aCodeGoesWhereTheSheetSays() = uiTest(Fixtures.unlocked().copy(entries = entries, codeImportSheet = CodeImportSheet(CodeImport.Gathered(codes)))) {
        // Untouched, each makes a new login, and says so.
        onAllNodesWithText("New login").assertCountEquals(2)
        assertEquals(2, CodeImport.resolve(entries, codes).newLogins.size)
        // Only logins that would take the code are offered: not one that has a code, nor bo's.
        onAllNodesWithText("New login")[0].performClick(); mainClock.advanceTimeBy(600)
        onNodeWithText("github.com · al").assertExists()
        onNodeWithText("github.com · has").assertDoesNotExist()
        onAllNodesWithText("github.com · bo").assertCountEquals(1)
        onNodeWithText("github.com · jo").performClick(); mainClock.advanceTimeBy(600)
        // jo is taken now: the other code is not offered it.
        onAllNodesWithText("github.com · jo").assertCountEquals(1)
        onNodeWithText("New login").performClick(); mainClock.advanceTimeBy(600)
        onAllNodesWithText("github.com · jo").assertCountEquals(1)
        onNodeWithText("github.com · al").assertExists()
    }
}
