// Unit tests of the desktop core's pure and file-level pieces: the store on
// disk (atomic writes, owner-only modes, levelled times, cut-short writes,
// the automatic-sync files), password import, single instance, QR codes,
// settings.
package com.vulti.desktop.core

import com.vulti.desktop.platform.dev.SoftwareDeviceKey
import com.vulti.engine.ImportException
import com.vulti.engine.PasswordImport
import com.vulti.engine.Sites
import com.vulti.engine.Vaults
import uniffi.vulti_ffi.Entry
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopStoreTest {
    private val dir: Path = Files.createTempDirectory("vs").resolve("store")
    private fun mode(p: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(p))
    private val tag = "ab".repeat(16)
    private val blobId = "cd".repeat(32)

    @Test fun ownerOnlyAndWhole() {
        val s = DesktopStore(dir)
        s.createSlots(mapOf(tag to byteArrayOf(1), "ef".repeat(16) to byteArrayOf(2)))
        s.writeSlot(tag, byteArrayOf(9, 9))
        s.saveMain(byteArrayOf(3)); s.saveQuick(byteArrayOf(4)); s.addInbox(byteArrayOf(5)); s.writeBlob(blobId, byteArrayOf(6))
        assertTrue(s.readSlot(tag)!!.contentEquals(byteArrayOf(9, 9)))
        assertTrue(s.loadMain()!!.contentEquals(byteArrayOf(3)))
        assertEquals(1, s.inbox().size)
        assertTrue(s.hasBlob(blobId))
        if (Fs.posix) {
            Files.walk(dir).use { all ->
                all.forEach { p -> assertEquals(if (Files.isDirectory(p)) "rwx------" else "rw-------", mode(p), p.toString()) }
            }
        }
        // No temp files are left behind.
        Files.walk(dir).use { all -> assertTrue(all.noneMatch { it.name.endsWith(".tmp") }) }
        s.saveMain(null); assertNull(s.loadMain())
        s.deleteBlob(blobId); assertFalse(s.hasBlob(blobId))
        s.removeInbox(s.inbox().keys.single()); assertTrue(s.inbox().isEmpty())
        s.deleteAllSlots(); assertFalse(s.hasSlots())
    }

    @Test fun inboxMetaAndDoneList() {
        val s = DesktopStore(dir)
        val main = byteArrayOf(3, 1, 4)
        s.saveMain(main)
        val mark = com.vulti.engine.Vaults.inboxMark(main)
        s.addInbox(mark + byteArrayOf(1), null, com.vulti.engine.InboxMeta(blobId, false).toBytes())
        s.addInbox(mark + byteArrayOf(2), null, com.vulti.engine.InboxMeta("", true).toBytes())
        // The meta files are not items; a carried copy is not this device's save for the daily reminder.
        assertEquals(2, s.inbox().size)
        assertEquals(setOf(blobId, ""), s.inboxMeta().values.map { com.vulti.engine.InboxMeta.from(it)!!.blob }.toSet())
        assertEquals(1, DesktopStore.unsyncedSaves(dir).size)
        s.inbox().keys.forEach { s.removeInbox(it) }
        assertTrue(s.inbox().isEmpty() && s.inboxMeta().isEmpty())
        Files.list(dir.resolve("inbox")).use { assertEquals(0L, it.count()) }
        s.saveInboxDone("ab".repeat(16).toByteArray()); assertEquals("ab".repeat(16), String(s.loadInboxDone()!!))
        s.saveInboxDone(null); assertNull(s.loadInboxDone())
    }

    @Test fun refusesNamesThatAreNotIds() {
        val s = DesktopStore(dir)
        s.createSlots(mapOf(tag to byteArrayOf(1)))
        assertFailsWith<IllegalArgumentException> { s.readSlot("../main.vault") }
        assertFailsWith<IllegalArgumentException> { s.writeSlot("AB", byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { s.writeBlob("../../x", byteArrayOf()) }
        assertFailsWith<IllegalArgumentException> { s.removeInbox("../x") }
    }

    @Test fun cutShortWritesAreCleanedUp() {
        val s = DesktopStore(dir)
        s.createSlots(mapOf(tag to byteArrayOf(1)))
        // What a crash mid-write leaves: temp files beside the real ones, and a half-made slots folder.
        Files.write(dir.resolve("slots/.0123.tmp"), byteArrayOf(7))
        Files.write(dir.resolve(".main.tmp"), byteArrayOf(7))
        Files.createDirectories(dir.resolve("abcd.tmp")).also { Files.write(it.resolve(tag), byteArrayOf(1)) }
        val again = DesktopStore(dir)
        Files.walk(dir).use { all -> assertTrue(all.noneMatch { it.name.endsWith(".tmp") }) }
        assertTrue(again.readSlot(tag)!!.contentEquals(byteArrayOf(1)))
        assertEquals(listOf(tag), again.slotFiles().map { it.name })
    }

    @Test fun slotTimesAreLevelled() {
        val s = DesktopStore(dir)
        val tags = (0 until 6).map { "%032x".format(it) }
        s.createSlots(tags.associateWith { byteArrayOf(it.length.toByte()) })
        s.saveQuick(byteArrayOf(1))
        val old = FileTime.fromMillis(1_000_000)
        s.slotFiles().forEach { Fs.setTimes(it, old) }
        Thread.sleep(20)
        s.writeSlot(tags[2], byteArrayOf(8)) // a change to one vault's slot ...
        val times = s.slotFiles().map { Files.getLastModifiedTime(it) }.toSet() + Files.getLastModifiedTime(s.quickPath)
        assertEquals(1, times.size, "... leaves every slot and the quick store with one time")
        assertTrue(times.single() > old)
        assertEquals(6, s.slotFiles().size)
    }

    @Test fun activityBoxIsKeptAndLevelled() {
        val s = DesktopStore(dir)
        assertTrue(s.keepsActivity)
        assertNull(s.loadActivity())
        val tags = (0 until 6).map { "%032x".format(it) }
        s.createSlots(tags.associateWith { byteArrayOf(1) })
        s.saveActivity(byteArrayOf(7, 7))
        assertTrue(s.loadActivity()!!.contentEquals(byteArrayOf(7, 7)))
        val file = dir.resolve("activity.bin")
        if (Fs.posix) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        Fs.setTimes(file, FileTime.fromMillis(1_000_000))
        Thread.sleep(20)
        s.writeSlot(tags[1], byteArrayOf(2))
        // A slot write levels the activity box with the slots: its time does not tell which vault was unlocked.
        assertEquals(Files.getLastModifiedTime(s.slotFiles().first()), Files.getLastModifiedTime(file))
        s.saveActivity(null)
        assertFalse(Files.exists(file))
    }

    @Test fun automaticSyncFilesBesideTheMainVault() {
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

    @Test fun vaultsOnTheDesktopStore() {
        val key = SoftwareDeviceKey.ephemeral()
        val v = Vaults(DesktopStore(dir), key)
        v.ensureSlots()
        val n = DesktopStore(dir).slotFiles().size
        assertTrue(n in 5..11, "5 to 11 fillers")
        key.authorize(5_000)
        val at = v.locate("home")
        assertTrue(at.isEmpty)
        at.close()
        assertEquals(n, DesktopStore(dir).slotFiles().size, "looking writes nothing")
    }
}

class PasswordImportTest {
    @Test fun csv() {
        val rows = PasswordImport.parseCsv("﻿a,\"b,c\",\"d\"\"e\"\r\n\"line\nbreak\",x,\n\n")
        assertEquals(listOf(listOf("a", "b,c", "d\"e"), listOf("line\nbreak", "x", "")), rows)
    }

    @Test fun plan() {
        val existing = listOf(PasswordImport.newEntry("dup.com", "me", "pw"))
        val csv = "name,url,username,password,note,otpauth\n" +
            "Dup,https://dup.com/,ME,pw,,\n" + // username case differs: same login
            "Bank,https://www.Bank.com:443/login, me ,  spaced  ,n,otpauth://totp/Bank:me?secret=JBSWY3DPEHPK3PXP&issuer=Bank\n" +
            "Bank again,https://www.bank.com, me , spaced ,,\n" +
            "Bank,https://www.bank.com,me,  spaced  ,,\n" + // repeated in the file
            "Router admin,,,,,\n" +
            "Server notes,,,,keep this,\n"
        val p = PasswordImport.plan(csv.toByteArray(), existing)
        // Like PasswordImport.swift: "Dup" is in the vault, the second "Bank" repeats the
        // first, and the two notes-only rows differ, so both are kept.
        assertEquals(1, p.duplicates)
        assertEquals(1, p.repeated)
        assertEquals(0, p.unusable, "a title alone becomes a note")
        val bank = p.entries.first { it.host == "bank.com" && it.password == "  spaced  " }
        assertEquals("me", bank.username)
        assertEquals("JBSWY3DPEHPK3PXP", bank.totp?.secret)
        assertTrue(bank.quick)
        val notes = p.entries.filter { it.host == "" }
        assertTrue(notes.none { it.quick })
        assertEquals(listOf("Router admin", "Server notes\nkeep this"), notes.map { it.notes })
    }

    @Test fun refusals() {
        assertEquals(ImportException.noColumns.message, assertFailsWith<ImportException> { PasswordImport.plan("a,b\n1,2".toByteArray(), emptyList()) }.message)
        assertEquals(ImportException.empty.message, assertFailsWith<ImportException> { PasswordImport.plan("url,password\n".toByteArray(), emptyList()) }.message)
        assertEquals(ImportException.notText.message, assertFailsWith<ImportException> { PasswordImport.plan(byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0), emptyList()) }.message)
        val two = PasswordImport.plan("url,password\na.com,1\nb.com,2".toByteArray(), emptyList())
        // A subdomain is its root domain: the same login on login.dup.com is in the vault already,
        // and www.sub.com / app.sub.com in one file are one login.
        val sub = PasswordImport.plan("url,username,password\nhttps://login.dup.com/x,me,pw\nhttps://www.sub.com,a,1\nhttps://app.sub.com,a,1\nhttps://other.com,me,pw".toByteArray(), listOf(PasswordImport.newEntry("dup.com", "me", "pw")))
        assertEquals(1, sub.duplicates)
        assertEquals(1, sub.repeated)
        assertEquals(listOf("sub.com", "other.com"), sub.entries.map { it.host })
        val already: List<Entry> = listOf(two.entries[0])
        assertEquals(listOf("b.com"), PasswordImport.notIn(already, two.entries).map { it.host })
        assertEquals("bank.com", Sites.clean("HTTPS://user@Bank.com:8443/x?y#z"))
    }
}

class SingleInstanceTest {
    @Test fun secondLaunchHandsOver() {
        val dir = Files.createTempDirectory("vi")
        val first = SingleInstance(dir)
        val got = CompletableFuture<List<String>>()
        first.onRaise = { got.complete(it) }
        assertTrue(first.acquire(emptyList()))
        if (Fs.posix) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("app.port"))))
        val second = SingleInstance(dir)
        assertFalse(second.acquire(listOf("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP")))
        assertEquals(listOf("otpauth://totp/x?secret=JBSWY3DPEHPK3PXP"), got.get(5, TimeUnit.SECONDS))
        // Without the token: no answer, no raise.
        val port = Files.readString(dir.resolve("app.port")).split(' ')[0].toInt()
        java.net.Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write("{\"token\":\"wrong\",\"args\":[]}\n".toByteArray())
            assertNull(s.getInputStream().bufferedReader().readLine())
        }
        first.close()
        // Once the first has gone, the next launch is the first again.
        val third = SingleInstance(dir)
        assertTrue(third.acquire(emptyList()))
        third.close()
    }
}

class QrAndPrefsTest {
    @Test fun qrRoundTrip() {
        val text = "VULTI1:" + "0123456789ABCDEF".repeat(12) + ":home"
        val m = QrCodes.matrix(text)
        assertEquals(text, QrCodes.decode(QrCodes.image(m, 4)))
        assertNull(QrCodes.decode(java.awt.image.BufferedImage(50, 50, java.awt.image.BufferedImage.TYPE_INT_RGB)))
        val f = Files.createTempFile("vq", ".png")
        javax.imageio.ImageIO.write(QrCodes.image(m), "png", f.toFile())
        assertEquals(text, QrCodes.decode(f))
        Files.writeString(f, "not a picture")
        assertNull(QrCodes.decode(f))
    }

    @Test fun prefs() {
        val file = Files.createTempDirectory("vp").resolve("settings.json")
        val p = Prefs(file)
        p.set("autoLock", 15); p.set("get", "1 2 3"); p.set("help.intro", true)
        val q = Prefs(file)
        assertEquals(15, q.int("autoLock", 5)); assertEquals("1 2 3", q.string("get")); assertTrue(q.bool("help.intro"))
        Files.writeString(file, "{broken")
        assertEquals(5, Prefs(file).int("autoLock", 5), "a broken file is ignored")
    }

    /** ZXing alone misses about 2 in 100 of these; decode must read every one. */
    @Test fun everyCodeReadsBack() {
        val r = java.util.Random(1)
        repeat(500) {
            val hex = (1..196).map { "0123456789ABCDEF"[r.nextInt(16)] }.joinToString("")
            val text = "VULTI1:$hex.686F6D65"
            assertEquals(text, QrCodes.decode(QrCodes.image(QrCodes.matrix(text))), "code $it")
        }
    }
}
