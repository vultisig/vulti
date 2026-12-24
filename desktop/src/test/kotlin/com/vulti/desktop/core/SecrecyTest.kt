// What Vulti keeps out of logs, clipboard managers and its JSON reader.
package com.vulti.desktop.core

import com.vulti.desktop.platform.linux.SecretText
import com.vulti.engine.PasswordImport
import com.vulti.engine.Json
import com.vulti.engine.MyAsk
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.SystemFlavorMap
import java.io.InputStream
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
            Screen.EditSharedNote("1", "t", p), UiState(Screen.AddLocked(password = p)), PasswordImport.plan("url,username,password\nexample.com,ann,$p\n".toByteArray(), emptyList()),
            AgentFill("r", "f", "u", p, p, p), BrowserGenerated(p, 4, true, true),
            MyAsk("1", "example.com", "ann", 0, MyAsk.State.GIVEN, p, 0, p), SecretText(p),
        )
        for (v in held) assertFalse(p in "$v", "${v::class.simpleName} prints it: $v")
    }

    @Test fun aSecretOnLinuxCarriesTheManagersMark() {
        val t = SecretText("hunter2")
        assertEquals("hunter2", t.getTransferData(DataFlavor.stringFlavor))
        assertTrue(SecretText.hint in t.transferDataFlavors)
        assertEquals("secret", (t.getTransferData(SecretText.hint) as InputStream).readBytes().decodeToString())
        assertEquals(listOf(SecretText.HINT), (SystemFlavorMap.getDefaultFlavorMap() as SystemFlavorMap).getNativesForFlavor(SecretText.hint))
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
