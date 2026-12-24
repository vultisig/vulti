package com.vulti.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Refreshing a device's key (Repin.kt): which pins an unlock writes again. */
class RepinTest {
    private fun pin(ec: Int, pq: Int) = (ByteArray(65) { ec.toByte() }.also { it[0] = 4 }) + ByteArray(1952) { pq.toByte() }
    private val roster = mapOf(1 to pin(1, 1), 2 to pin(2, 2), 3 to pin(3, 3))

    @Test fun theSameP256KeyWithANewPqKeyIsAChange() {
        assertTrue(Repin.changed(roster, 1, pin(1, 9)))
        assertFalse(Repin.changed(roster, 1, pin(1, 1)))
        assertFalse(Repin.changed(roster, 1, pin(7, 9)))
        assertFalse(Repin.changed(roster, 1, pin(1, 1).copyOf(65)))
        assertArrayEquals(pin(1, 9), Repin.entry(roster, 1, pin(1, 9))[1])
    }

    @Test fun aNewP256KeyOrAnotherDevicesKeyIsRefused() {
        assertThrows(Repin.Refused::class.java) { Repin.entry(roster, 1, pin(7, 9)) }
        assertThrows(Repin.Refused::class.java) { Repin.entry(roster, 1, pin(2, 2)) }
        assertThrows(Repin.Refused::class.java) { Repin.entry(roster, 1, ByteArray(65) { 1 }) }
    }

    @Test fun afterUnlockWritesThePeerAndThisDevice() {
        assertNull(Repin.afterUnlock(roster, me = 3, peerId = 1, peerPin = pin(1, 1), own = pin(3, 3)))
        val peer = Repin.afterUnlock(roster, me = 3, peerId = 1, peerPin = pin(1, 9), own = pin(3, 3))!!
        assertArrayEquals(pin(1, 9), peer[1])
        val own = Repin.afterUnlock(roster, me = 1, peerId = 3, peerPin = pin(3, 3), own = pin(1, 9))!!
        assertArrayEquals(pin(1, 9), own[1])
        // A new P-256 key is never written.
        assertNull(Repin.afterUnlock(roster, me = 3, peerId = 1, peerPin = pin(7, 9), own = pin(3, 3)))
    }
}
