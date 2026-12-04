package com.vulti.desktop.platform.windows

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsPureTest {
    /** IIDs published in the Windows SDK headers (windows.foundation.collections.h, windows.foundation.h). */
    @Test fun parameterizedIidsMatchTheSdk() {
        assertEquals(UUID.fromString("e2fcc7c1-3bfc-5a0b-b2b0-72e769d1cb7e"),
            WinRtGuid.parameterized("pinterface({faa585ea-6214-4217-afda-7f46de5869b3};string)"), "IIterable<HSTRING>")
        assertEquals(UUID.fromString("cdb5efb3-5788-509d-9be1-71ccb8a3362a"),
            WinRtGuid.parameterized("pinterface(${WinRtGuid.signature(WinRtGuid.IASYNC_OPERATION)};b1)"), "IAsyncOperation<boolean>")
    }

    @Test fun userConsentResultIid() {
        // Same algorithm and inputs as above; the value windows-rs / the SDK use for
        // IAsyncOperation<UserConsentVerificationResult>.
        assertEquals(UUID.fromString("fd596ffd-2318-558f-9dbe-d21df43764a5"), WinRtGuid.asyncOperationOfEnum(WinRtGuid.RESULT_ENUM))
    }

    @Test fun guidMemoryLayoutIsLittleEndianFields() {
        val u = UUID.fromString("00112233-4455-6677-8899-aabbccddeeff")
        assertContentEquals(
            byteArrayOf(0x33, 0x22, 0x11, 0x00, 0x55, 0x44, 0x77, 0x66, 0x88.toByte(), 0x99.toByte(),
                0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte(), 0xdd.toByte(), 0xee.toByte(), 0xff.toByte()),
            WinRtGuid.memoryLayout(u))
        assertEquals(u, WinRtGuid.fromBigEndian(WinRtGuid.bigEndian(u)))
    }

    @Test fun sidSplitting() {
        assertEquals("S-1-5-21-1004336348-1177238915-682003330" to 1001L, WinSid.split("S-1-5-21-1004336348-1177238915-682003330-1001"))
        assertEquals("S-1-5-21-1-2-3" to 4294967295L, WinSid.split("s-1-5-21-1-2-3-4294967295"))
        assertNull(WinSid.split("S-1-5-21-1-2-3-4294967296"))
        assertNull(WinSid.split("S-1-5"))
        assertNull(WinSid.split("S-1-5-21-x-1001"))
        assertNull(WinSid.split("S-1-5-21-1-2-3-1001)(A;;FA;;;WD"))
    }

    @Test fun sharedFolderSddl() {
        val owner = "S-1-5-21-1-2-3-1001"
        val d = WinSddl.folder(owner)
        assertTrue(d.startsWith("D:P"), "protected: nothing inherited from C:\\Users\\Public")
        assertTrue(d.contains("(A;;0x1200af;;;BU)"))
        assertTrue(d.contains("(A;OICIIO;FA;;;CO)"))
        assertTrue(d.contains("(A;OICIIO;FR;;;BU)"))
        assertTrue(d.contains("(A;;FA;;;$owner)"))
        // Users never get delete, delete-child (0x40), write-DAC or full control on the folder.
        assertEquals(0, WinSddl.USERS_FOLDER_RIGHTS and 0x40)
        assertEquals(0, WinSddl.USERS_FOLDER_RIGHTS and 0x10000)
        assertEquals(0, WinSddl.USERS_FOLDER_RIGHTS and 0x40000)
        assertFalse(Regex("\\(A;[A-Z]*;FA;;;BU\\)").containsMatchIn(d))
        assertEquals("D:P(A;;FA;;;SY)(A;;FA;;;BA)(A;;FA;;;$owner)(A;;FR;;;BU)", WinSddl.file(owner))
        assertFailsWith<IllegalArgumentException> { WinSddl.file("WD)(A;;FA;;;WD") }
    }

    @Test fun creatorDeleteChildDependsOnDepth() {
        val owner = "S-1-5-21-1-2-3-1001"
        val root = java.nio.file.Paths.get("/pub/Vulti")
        fun deletes(rel: String) = WinSddl.creatorDeletesChildren(root, if (rel.isEmpty()) root else root.resolve(rel))
        assertFalse(deletes(""))
        assertFalse(deletes("people"))
        assertFalse(deletes("shares"))
        assertFalse(deletes("inbox"))
        assertTrue(deletes("inbox/mark1"))
        assertTrue(deletes("shares/1002"))
        assertTrue(deletes("x/../inbox/mark1"))
        assertFalse(deletes("inbox/../people"))
        assertTrue(WinSddl.creatorDeletesChildren(null, root))

        // Creator of inbox/<mark>/: full control (FA includes FILE_DELETE_CHILD 0x40).
        val managed = WinSddl.folder(owner, creatorDeletesChildren = true)
        assertTrue(managed.contains("(A;;FA;;;$owner)"))
        // Creator of people/: no delete-child, no full control, but may delete or re-ACL the folder itself.
        val kept = WinSddl.folder(owner, creatorDeletesChildren = false)
        assertFalse(kept.contains("(A;;FA;;;$owner)"))
        assertTrue(kept.contains("(A;;0x%x;;;$owner)".format(WinSddl.CREATOR_KEEP_RIGHTS)))
        assertEquals(0, WinSddl.CREATOR_KEEP_RIGHTS and 0x40)
        assertEquals(0x10000, WinSddl.CREATOR_KEEP_RIGHTS and 0x10000)
        assertEquals(0x40000, WinSddl.CREATOR_KEEP_RIGHTS and 0x40000)
        // Other accounts never get delete-child in either.
        for (d in listOf(managed, kept)) {
            assertTrue(d.contains("(A;;0x1200af;;;BU)"))
            assertTrue(d.contains("(A;OICIIO;FA;;;CO)"), "each file's creator can delete its own file")
        }
    }

    @Test fun lockMessages() {
        assertTrue(WinLockEvents.shouldLock(WinLockEvents.WM_WTSSESSION_CHANGE, WinLockEvents.WTS_SESSION_LOCK.toLong()))
        assertTrue(WinLockEvents.shouldLock(WinLockEvents.WM_WTSSESSION_CHANGE, WinLockEvents.WTS_CONSOLE_DISCONNECT.toLong()))
        assertTrue(WinLockEvents.shouldLock(WinLockEvents.WM_WTSSESSION_CHANGE, WinLockEvents.WTS_SESSION_LOGOFF.toLong()))
        assertFalse(WinLockEvents.shouldLock(WinLockEvents.WM_WTSSESSION_CHANGE, 0x8)) // WTS_SESSION_UNLOCK
        assertTrue(WinLockEvents.shouldLock(WinLockEvents.WM_POWERBROADCAST, WinLockEvents.PBT_APMSUSPEND.toLong()))
        assertFalse(WinLockEvents.shouldLock(WinLockEvents.WM_POWERBROADCAST, 0x12)) // PBT_APMRESUMEAUTOMATIC
        assertTrue(WinLockEvents.shouldLock(WinLockEvents.WM_ENDSESSION, 1))
        assertFalse(WinLockEvents.shouldLock(WinLockEvents.WM_ENDSESSION, 0))
        assertFalse(WinLockEvents.shouldLock(0x0001, 0))
    }

    /** Join's profile: WPA as WPA2-Personal, the name and key escaped, the SSID's bytes in hex; an open one has no key. */
    @Test fun wifiProfile() {
        val xml = WlanProfile.xml(com.vulti.desktop.platform.WifiNetwork("Café & <Home>", "p\"w'<>&", "WPA"))
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
        fun text(tag: String) = doc.getElementsByTagName(tag).item(0)?.textContent
        kotlin.test.assertEquals("Café & <Home>", text("name"))
        kotlin.test.assertEquals(WlanProfile.hex("Café & <Home>"), text("hex"))
        kotlin.test.assertEquals("436166C3A92026203C486F6D653E", WlanProfile.hex("Café & <Home>"))
        kotlin.test.assertEquals("WPA2PSK", text("authentication"))
        kotlin.test.assertEquals("AES", text("encryption"))
        kotlin.test.assertEquals("passPhrase", text("keyType"))
        kotlin.test.assertEquals("p\"w'<>&", text("keyMaterial"))
        val open = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(WlanProfile.xml(com.vulti.desktop.platform.WifiNetwork("Cafe", "", "None")).byteInputStream())
        kotlin.test.assertEquals("open", open.getElementsByTagName("authentication").item(0).textContent)
        kotlin.test.assertEquals(0, open.getElementsByTagName("sharedKey").length)
        kotlin.test.assertTrue("<encryption>WEP</encryption>" in WlanProfile.xml(com.vulti.desktop.platform.WifiNetwork("Old", "12345", "WEP")))
    }
}

