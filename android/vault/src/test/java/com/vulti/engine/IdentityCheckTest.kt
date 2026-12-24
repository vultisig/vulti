package com.vulti.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The launch identity check (IdentityCheck.kt): the 2026-12-20 incident's new ML-DSA keys are found and said. */
class IdentityCheckTest {
    private fun pin(ec: Int, pq: Int) = ByteArray(65) { ec.toByte() } + ByteArray(1952) { pq.toByte() }
    private val me = pin(1, 1)
    private val roster = mapOf(1 to me, 2 to pin(2, 2), 3 to pin(3, 3))

    @Test fun ownEntryMatches() {
        assertEquals(IdentityCheck.Result.OK, IdentityCheck.compare(me, roster))
        assertEquals(IdentityCheck.Result.OK, IdentityCheck.compare(me, null))
        assertNull(IdentityCheck.message(IdentityCheck.Result.OK, null))
    }

    @Test fun newPqKeyUnderTheSameP256KeyIsFound() {
        assertEquals(IdentityCheck.Result.PQ_CHANGED, IdentityCheck.compare(pin(1, 9), roster))
    }

    @Test fun anotherKeyIsFound() {
        assertEquals(IdentityCheck.Result.KEY_CHANGED, IdentityCheck.compare(pin(7, 1), roster))
    }

    @Test fun theLineSaysWhenAndWhatToDo() {
        val m = IdentityCheck.message(IdentityCheck.Result.PQ_CHANGED, 1_798_000_000_000)!!
        assertTrue(m.startsWith("This device's key changed on "))
        assertTrue(m.endsWith("to refresh it."))
        assertTrue(IdentityCheck.message(IdentityCheck.Result.KEY_CHANGED, null)!!.endsWith("Add it again with Add device."))
    }

    @Test fun fingerprintsAndLogLine() {
        val fp = IdentityCheck.fingerprint(me)
        assertTrue(fp.matches(Regex("p256=[0-9a-f]{16} mldsa=[0-9a-f]{16}")))
        val line = IdentityCheck.line(pin(1, 9), null, roster, null)
        assertTrue(line, line.contains("check: PQ_CHANGED") && line.contains("1=[") && !line.contains("(me)"))
        assertTrue(IdentityCheck.line(me, null, roster, null).contains("1 (me)="))
        assertTrue(IdentityCheck.line(null, listOf("vulti-identity"), roster, null).contains("own LOST"))
    }
}
