// A password for a site's length limit (AgentPasswordStyle.fitted): nothing
// is thrown away for being long, so nothing comes up more often than the
// style says. The same checks as apple/Harness/AgentTest.swift fittedTest.
package com.vulti.desktop.core

import uniffi.vulti_ffi.PasswordStyle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FittedPasswordTest {
    private val three = PasswordStyle(3u, true, true)

    /** Exactly the limit, not "at most": shorter ones would mean short words were favoured. */
    @Test fun aShortLimitIsExactlyThatManyCharacters() {
        for (limit in listOf(8, 14, 16, 27)) {
            assertEquals(setOf(limit), (1..200).map { AgentPasswordStyle.fitted(three, limit).length }.toSet(), "limit $limit")
        }
    }

    @Test fun aLimitEveryPasswordFitsKeepsTheStyle() {
        val all = (1..4000).map { AgentPasswordStyle.fitted(three, 28) }
        assertTrue(all.all { p -> p.length <= 28 && p.count { it.isUpperCase() } == 3 })
    }

    @Test fun kindsLeftOutStayLeftOut() {
        val none = PasswordStyle(3u, false, false)
        assertTrue((1..200).all { AgentPasswordStyle.fitted(none, 12).all(Char::isLetter) })
    }

    /** Each of the 18 strings of 3 from "ab" and "1" with both kinds, about 1000 times in 18,000. */
    @Test fun everyOutcomeIsEquallyLikely() {
        val seen = (1..18_000).groupingBy { AgentPasswordStyle.drawn(3, listOf("ab", "1")) }.eachCount()
        assertEquals(18, seen.size)
        assertTrue(seen.values.all { it in 800..1200 }, "$seen")
    }
}
