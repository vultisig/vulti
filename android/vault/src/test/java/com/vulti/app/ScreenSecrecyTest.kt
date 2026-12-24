package com.vulti.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which screens may be captured, and that a screen never prints what is on it. */
class ScreenSecrecyTest {
    @Test fun screensWithSecretsAreKeptOutOfScreenshots() {
        val secret = listOf(
            Screen.CodeAsk("example.com", "ann"), Screen.EditSharedNote("1", "Wi-Fi", "the password"),
            Screen.Home(), Screen.AddLocked(password = "p"), Screen.Edit(null), Screen.Detail("1"), Screen.VaultList,
            Screen.NoVault("my vault"), Screen.KeyOpen, Screen.NeedCode("t", "h", "my vault"), Screen.BotAlways("m"),
            Screen.GrantLogins("m", "g"), Screen.Busy(hint = "my vault"), Screen.ShowCode("qr", "t"), Screen.ExportKey,
        )
        for (s in secret) assertFalse("$s", mayBeCaptured(s))
        for (s in listOf(Screen.Scan, Screen.ShareCode("qr"), Screen.ShareAsk("Ann"), Screen.Busy("Finding"))) assertTrue("$s", mayBeCaptured(s))
    }

    @Test fun aScreenPrintsItsNameOnly() {
        assertEquals("AddLocked", Screen.AddLocked("example.com", "ann", "hunter2").toString())
        assertEquals("ShowCode", Screen.ShowCode("the qr", "t").toString())
        assertEquals("Edit", Screen.Edit(null, password = "hunter2").toString())
    }
}
