package com.vulti.desktop.core

import com.vulti.engine.*
import uniffi.vulti_ffi.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

/** The small rules the core has: what the apps make of them. */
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
    @Test fun whatDoesNotReadIsNoCode() {
        for (t in listOf("hello", "otpauth://totp/x", "otpauth-migration://offline?data=%"))
            assertNull(CodeImport.scan(CodeImport.Gathered(), t))
        assertNotEquals(codeSite("GitHub", true), codeSite("GitHub", false), "a new login's site is guessed on Apple's only")
    }
}
