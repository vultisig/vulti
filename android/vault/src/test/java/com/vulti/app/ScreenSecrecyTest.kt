package com.vulti.app

import org.junit.Assert.assertEquals
import org.junit.Test

/** A screen never prints what is on it. */
class ScreenSecrecyTest {
    @Test fun aScreenPrintsItsNameOnly() {
        assertEquals("AddLocked", Screen.AddLocked("example.com", "ann", "hunter2").toString())
        assertEquals("ShowCode", Screen.ShowCode("the qr", "t").toString())
        assertEquals("Edit", Screen.Edit(null, password = "hunter2").toString())
    }
}
