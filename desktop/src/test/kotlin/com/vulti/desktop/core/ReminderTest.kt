// The daily reminder's timing rule (Reminder.decide, a pure function), its
// words, the inbox scan it reads (DesktopStore.unsyncedSaves), `Vulti
// --remind`'s one check (Reminder.once); the automatic-sync files of the
// store; and the mDNS helpers that tell an automatic-sync host from a QR host.
package com.vulti.desktop.core

import com.vulti.engine.Vaults
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDateTime
import java.time.ZoneId
import javax.jmdns.ServiceInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReminderTest {
    private val zone = ZoneId.of("Europe/Berlin")
    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0) = LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()
    private val hour = 60 * 60_000L

    @Test fun nothingWaitingCancels() {
        assertEquals(Reminder.Decision(false, null), Reminder.decide(emptyList(), at(2026, 12, 3, 10, 5), 0, zone))
    }

    @Test fun beforeTenItWaitsForTen() {
        val saves = listOf(at(2026, 12, 1, 9))
        assertEquals(Reminder.Decision(false, at(2026, 12, 3, 10)), Reminder.decide(saves, at(2026, 12, 3, 9, 59), 0, zone))
    }

    @Test fun atTenWithAnOldSaveItFires() {
        val saves = listOf(at(2026, 12, 2, 21, 59))
        val d = Reminder.decide(saves, at(2026, 12, 3, 10), 0, zone)
        assertTrue(d.fire)
        assertEquals(at(2026, 12, 4, 10), d.nextAtMs)
    }

    @Test fun aSaveAtMostTwelveHoursOldAtTenWaitsForTomorrow() {
        // 22:00 the evening before: exactly 12 hours at 10:00, not more.
        val saves = listOf(at(2026, 12, 2, 22))
        assertEquals(Reminder.Decision(false, at(2026, 12, 4, 10)), Reminder.decide(saves, at(2026, 12, 3, 10), 0, zone))
        // Later that day it is older, but it is measured at 10:00: no catch-up for it.
        assertFalse(Reminder.decide(saves, at(2026, 12, 3, 18), 0, zone).fire)
        // The next day it fires.
        assertTrue(Reminder.decide(saves, at(2026, 12, 4, 10, 1), 0, zone).fire)
    }

    @Test fun onceADay() {
        val saves = listOf(at(2026, 12, 1, 8))
        val fired = at(2026, 12, 3, 10, 1)
        assertFalse(Reminder.decide(saves, at(2026, 12, 3, 10, 2), fired, zone).fire)
        assertFalse(Reminder.decide(saves, at(2026, 12, 3, 23, 59), fired, zone).fire)
        assertFalse(Reminder.decide(saves, at(2026, 12, 4, 9, 59), fired, zone).fire)
        assertTrue(Reminder.decide(saves, at(2026, 12, 4, 10), fired, zone).fire, "and again the next day while it waits")
    }

    @Test fun aLaunchAfterTenCatchesUpThatDayOnly() {
        val saves = listOf(at(2026, 12, 1, 8))
        // Not running at 10:00, launched at 15:00: today's, once.
        assertTrue(Reminder.decide(saves, at(2026, 12, 3, 15), at(2026, 12, 1, 10), zone).fire)
        // Launched at 08:00: yesterday's missed one is not shown now; today's at 10:00.
        assertEquals(Reminder.Decision(false, at(2026, 12, 3, 10)), Reminder.decide(saves, at(2026, 12, 3, 8), at(2026, 12, 1, 10), zone))
    }

    @Test fun aClockSetBackDoesNotSilenceIt() {
        val saves = listOf(at(2026, 12, 1, 8))
        assertTrue(Reminder.decide(saves, at(2026, 12, 3, 10, 30), at(2026, 12, 9, 10), zone).fire)
    }

    @Test fun tenOClockAcrossDaylightSaving() {
        // Berlin goes to summer time at 02:00 on 29 March 2026: 10:00 to 10:00 is 23 hours.
        val d = Reminder.decide(listOf(at(2026, 3, 20, 8)), at(2026, 3, 28, 11), 0, zone)
        assertEquals(at(2026, 3, 29, 10), d.nextAtMs)
        assertEquals(23 * hour, d.nextAtMs!! - at(2026, 3, 28, 10))
    }

    @Test fun words() {
        assertEquals("1 password saved on this computer hasn't synced yet. Open Vulti near your other devices to sync them.", Reminder.text(1))
        assertEquals("3 passwords saved on this computer haven't synced yet. Open Vulti near your other devices to sync them.", Reminder.text(3))
    }

    /** A store with a main vault and [items] in its inbox, each at its time. */
    private fun store(items: List<Pair<ByteArray, Long>>): Path {
        val dir = Files.createTempDirectory("vr")
        val s = DesktopStore(dir.resolve("store"))
        val main = byteArrayOf(1, 2, 3)
        s.saveMain(main)
        items.forEach { (body, _) -> s.addInbox(body) }
        // Each file's time is when it was queued.
        val files = Files.list(dir.resolve("store/inbox")).use { it.toList() }
        files.forEach { f ->
            val body = Files.readAllBytes(f)
            Files.setLastModifiedTime(f, FileTime.fromMillis(items.first { it.first.contentEquals(body) }.second))
        }
        return dir
    }

    @Test fun theInboxScanCountsOnlyTheMainVaultsSaves() {
        val mark = Vaults.inboxMark(byteArrayOf(1, 2, 3))
        val dir = store(listOf((mark + byteArrayOf(7)) to 1_000L, (mark + byteArrayOf(8)) to 2_000L, (ByteArray(8) + byteArrayOf(9)) to 3_000L))
        assertEquals(listOf(1_000L, 2_000L), DesktopStore.unsyncedSaves(dir.resolve("store")).sorted())
        assertEquals(listOf(1_000L, 2_000L), DesktopStore(dir.resolve("store")).unsyncedSaves().sorted())
        // A member's inbox does not remind.
        Files.write(dir.resolve("store/member.json"), byteArrayOf(1))
        assertTrue(DesktopStore.unsyncedSaves(dir.resolve("store")).isEmpty())
        // No main vault: nothing.
        assertTrue(DesktopStore.unsyncedSaves(Files.createTempDirectory("vr")).isEmpty())
    }

    @Test fun remindOnceFiresAndRecordsIt() {
        val mark = Vaults.inboxMark(byteArrayOf(1, 2, 3))
        val now = System.currentTimeMillis()
        val dir = store(listOf((mark + byteArrayOf(7)) to now - 3 * 24 * hour, (mark + byteArrayOf(8)) to now - 2 * 24 * hour))
        val local = ZoneId.systemDefault()
        val ten = java.time.LocalDate.now(local).atTime(10, 30).atZone(local).toInstant().toEpochMilli()
        val shown = mutableListOf<String>()
        assertTrue(Reminder.once(dir, ten) { shown += it })
        assertEquals(listOf(Reminder.text(2)), shown)
        assertFalse(Reminder.once(dir, ten + 60_000) { shown += it }, "recorded: not twice the same day")
        // Off in Settings: never.
        Prefs(dir.resolve("settings.json")).set(Reminder.PREF, false)
        assertFalse(Reminder.once(dir, ten + 24 * hour) { shown += it })
        assertEquals(1, shown.size)
    }

    @Test fun automaticSyncFilesBesideTheMainVault() {
        val dir = Files.createTempDirectory("vr").resolve("store")
        val s = DesktopStore(dir)
        s.saveMainRoster(byteArrayOf(1)); s.saveDevicePackage(byteArrayOf(2)); s.saveWaitingShare(byteArrayOf(3))
        assertTrue(s.loadMainRoster()!!.contentEquals(byteArrayOf(1)))
        assertTrue(s.loadDevicePackage()!!.contentEquals(byteArrayOf(2)))
        assertTrue(s.loadWaitingShare()!!.contentEquals(byteArrayOf(3)))
        assertTrue(Files.isRegularFile(dir.resolve("main.roster")) && Files.isRegularFile(dir.resolve("device.bin")))
        assertTrue(Files.isRegularFile(dir.resolve("member/waiting.bin")), "a member's waiting package goes under member/")
        if (Fs.posix) listOf("main.roster", "device.bin", "member/waiting.bin").forEach {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(it))), it)
        }
        s.saveMainRoster(null); s.saveDevicePackage(null); s.saveWaitingShare(null)
        assertNull(s.loadMainRoster()); assertNull(s.loadDevicePackage()); assertNull(s.loadWaitingShare())
        assertFalse(Files.exists(dir.resolve("member/waiting.bin")))
    }

    @Test fun anAutomaticSyncHostIsNotAQrHost() {
        assertTrue(isAuto(ServiceInfo.create(Mdns.TYPE, "0123456789abcdef", 4000, 0, 0, mapOf("auto" to "1"))))
        assertFalse(isAuto(ServiceInfo.create(Mdns.TYPE, "Test PC", 4000, "")))
        assertTrue(isAutoName("0123456789abcdef"))
        assertFalse(isAutoName("0123456789ABCDEF"))
        assertFalse(isAutoName("Test PC"))
        assertFalse(isAutoName("0123456789abcde"))
    }
}
