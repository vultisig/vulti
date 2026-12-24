// What Vulti keeps out of logs, clipboard managers and its JSON reader.
package com.vulti.desktop.core

import com.vulti.engine.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SecrecyTest {
    @Test fun jsonIsReadByTheLetter() {
        fun one(s: String) = Json.parseObject("""{"a":$s}""")["a"]
        assertEquals("J\u00e9", one("\"\\u004A\\u00e9\""))
        for (bad in listOf("\\u+04a", "\\u-001", "\\u 04a", "\\u004", "\\u\u0661\u0661\u0661\u0661"))
            assertFailsWith<Exception>(bad) { one("\"$bad\"") }
        assertEquals(listOf<Any?>(0L, -12L, 1.5, 1e3, Long.MAX_VALUE), listOf("0", "-12", "1.5", "1E+3", "9223372036854775807").map(::one))
        for (bad in listOf("01", "1.", "-", "1e", "1.e3", "1e999", "1\u0663", "1-2", "--1")) assertFailsWith<Exception>(bad) { one(bad) }
    }
}
