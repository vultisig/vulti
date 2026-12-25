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
    @Test fun aLockedLookupIsRefusedAlike() {
        val r = Random(1)
        var s: GetLimit? = null
        var now = 100.0
        repeat(20_000) {
            now += listOf(0.0, 1.0, 119.5, 600.0, 5000.0, -300.0).random(r)
            val found = r.nextBoolean()
            assertEquals(GetThrottleBefore.turn(s, now), getTurn(s, now))
            assertEquals(GetThrottleBefore.used(s, now, found), getUsed(s, now, found))
            assertEquals(GetThrottleBefore.refused(s, now), getRefused(s, now))
            s = if (r.nextInt(5) == 0) getRefused(s, now) ?: s else getUsed(s, now, found)
        }
    }

    @Test fun aStoredNumberThatIsNoneLiftsNoLimit() {
        var kept = "NaN NaN 0.0"
        val t = GetThrottle({ kept }, { kept = it }, { 1.0 })
        repeat(5) { t.record(false) }
        if (RustCore.limits) assertEquals(600, t.waitSeconds())
        assertEquals(0u, GetThrottleBefore.turn(GetLimit(Double.NaN, Double.NaN, 0.0, null), 1.0).wait, "as it was: no limit")
    }
}
