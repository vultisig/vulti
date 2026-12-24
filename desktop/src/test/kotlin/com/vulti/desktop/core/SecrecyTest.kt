// What Vulti keeps out of logs, clipboard managers and its JSON reader.
package com.vulti.desktop.core

import com.vulti.engine.ImportPlan
import com.vulti.engine.Json
import com.vulti.engine.MyAsk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SecrecyTest {
    @Test fun nothingThatHoldsASecretPrintsIt() {
        val p = "hunter2-secret"
        val held = listOf(
            Screen.AddLocked("example.com", "ann", p), Screen.Edit(null, password = p), Screen.ShowCode("t", p),
            Screen.EditSharedNote("1", "t", p), UiState(Screen.AddLocked(password = p)), ImportPlan(listOf(com.vulti.engine.PasswordImport.newEntry("example.com", "ann", p)), 0, 0),
            AgentFill("r", "f", "u", p, p, p), BrowserGenerated(p, 4, true, true),
            MyAsk("1", "example.com", "ann", 0, MyAsk.State.GIVEN, p, 0, p),
        )
        for (v in held) assertFalse(p in "$v", "${v::class.simpleName} prints it: $v")
    }

    @Test fun jsonIsReadByTheLetter() {
        fun one(s: String) = Json.parseObject("""{"a":$s}""")["a"]
        assertEquals("J\u00e9", one("\"\\u004A\\u00e9\""))
        for (bad in listOf("\\u+04a", "\\u-001", "\\u 04a", "\\u004", "\\u\u0661\u0661\u0661\u0661"))
            assertFailsWith<Exception>(bad) { one("\"$bad\"") }
        assertEquals(listOf<Any?>(0L, -12L, 1.5, 1e3, Long.MAX_VALUE), listOf("0", "-12", "1.5", "1E+3", "9223372036854775807").map(::one))
        for (bad in listOf("01", "1.", "-", "1e", "1.e3", "1e999", "1\u0663", "1-2", "--1")) assertFailsWith<Exception>(bad) { one(bad) }
    }
}
