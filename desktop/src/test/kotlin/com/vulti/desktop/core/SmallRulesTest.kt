package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.*
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The small rules the core has taken over, beside the Kotlin there was ("...Before"), whichever is in use. */
class SmallRulesTest {
    // limits
    @Test fun aStoredNumberThatIsNoneLiftsNoLimit() {
        var kept = "NaN NaN 0.0"
        val t = GetThrottle({ kept }, { kept = it }, { 1.0 })
        repeat(5) { t.record(false) }
        assertEquals(600, t.waitSeconds())
    }

    // joins
    @Test fun aSentNameIsCutBetweenCharacters() {
        val key = "a".repeat(63) + "\uD83D\uDD11" // its 64th character is two of Kotlin's
        assertEquals(key, JoinProgress.clean(key))
        assertEquals("x".repeat(64), JoinProgress.clean("x".repeat(70)))
        assertNull(JoinProgress.clean("  "))
        assertEquals(mapOf(1 to "Mac"), JoinProgress.parse(mapOf("1" to " Mac ", "4" to "x", "2" to "", "3" to 5)))
    }

    // codes
    @Test fun importedCodesArePlacedAlike() {
        fun code(issuer: String, account: String, secret: String = "JBSWY3DPEHPK3PXP") = Totp(secret, issuer, account, 6u, 30u, TotpAlgorithm.SHA1)
        val jo = PasswordImport.newEntry("github.com", "jo", "p")
        val al = PasswordImport.newEntry("github.com", "al", "p")
        val has = PasswordImport.newEntry("bank.com", "jo", "p").copy(totp = code("Bank", "jo", "GEZDGNBVGY3TQOJQ"))
        val entries = listOf(jo, al, has)
        val codes = listOf(code("GitHub", "jo"), code("GitHub", "", "MZXW6YTBOI"), code("Acme Bank", "x"), has.totp!!, code("login.x.com", ""))
        for (choice in listOf(emptyMap(), mapOf(1 to al.id), mapOf(1 to ""), mapOf(1 to "gone"), mapOf(1 to has.id), mapOf(2 to al.id))) {
            val now = codeImportActions(entries, codes, choice.mapKeys { it.key.toUInt() }, false)
            assertEquals(CodeImportBefore.actions(entries, codes, choice), now)
            assertEquals(CodeAction.NewLogin("login.x.com"), now[4])
        }
        val again = listOf(code("github", "JO"), code("GitHub", "jo", "MZXW6YTBOI"), code("github", "jo", "mzxw6ytboi"))
        assertEquals(listOf(1u), codesNotHeld(codes, again))
        assertEquals(listOf(again[1]), CodeImportBefore.notHeld(codes, again))
        val link = "otpauth://totp/A:b?secret=JBSWY3DPEHPK3PXP"
        assertEquals(CodeImportBefore.read(link), readScannedCode(" $link\n"))
        for (t in listOf("hello", "otpauth://totp/x", "otpauth-migration://offline?data=%")) {
            assertNull(CodeImportBefore.read(t))
            assertTrue(runCatching { readScannedCode(t) }.exceptionOrNull() is CodeScanException)
        }
        assertNotEquals(codeSite("GitHub", true), codeSite("GitHub", false), "a new login's site is guessed on Apple's only")
    }
}
